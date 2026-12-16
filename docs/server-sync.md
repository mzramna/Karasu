# Sincronização com servidores: Yatagarasu e Suwayomi

O Karasu sincroniza a biblioteca com um servidor seu, que pode ser o **Yatagarasu** (o companheiro em Go,
`docs/yatagarasu-companion.md`) ou um **[Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server) oficial**,
ou os dois ao mesmo tempo. Os dois são *métodos de sincronização* do app que funcionam do mesmo jeito: o mesmo
interactor, o mesmo job, as mesmas preferências, a mesma tela e as mesmas regras de conflito. Só muda o "backend".

A sincronização é **100% iniciada pelo app**: o servidor nunca empurra nada.

## O modelo comum

```
SyncLibrary (app)  ──  monta o SyncPayload  ──►  SyncServer.reconcile(payload)  ──►  payload final  ──►  aplica no app
                                                     │
                       Yatagarasu: POST /api/sync/reconcile (o servidor reconcilia)
                       Suwayomi:   SuwayomiSyncServer (o app reconcilia pelo GraphQL oficial)
```

| Peça | Onde | O que faz |
| --- | --- | --- |
| `SyncServer` / `SyncServerSettings` / `SyncState` | `karasu/domain/sync/SyncServer.kt` | O contrato de um servidor: reconciliar, testar conexão, baixar CBZ, backups; as preferências e o estado de cada um (prefixo `yata_` ou `suwayomi_`). |
| `SyncServers` | `karasu/domain/sync/SyncServers.kt` | A lista dos servidores, na ordem em que o app tenta (Yatagarasu, Suwayomi). |
| `SyncLibrary` | `karasu/domain/sync/interactor/SyncLibrary.kt` | Monta o payload (biblioteca, capítulos com data da última mudança, categorias, fontes mescladas, rastreadores, notas, repositórios, extensões), chama `reconcile` e aplica o resultado. |
| `SyncMerge` | `karasu/domain/sync/SyncMerge.kt` | As regras de reconciliação, iguais às que o Yatagarasu aplica do lado dele. |
| `ServerSyncJob` | `eu/kanade/tachiyomi/data/sync/ServerSyncJob.kt` | Um job (WorkManager) por servidor: periódico, ao abrir o app, ao fechar o leitor, "Sincronizar agora". |
| `ServerChapterDownloader` | `karasu/data/sync/ServerChapterDownloader.kt` | Baixa o CBZ de um capítulo do primeiro servidor que o tiver, antes de ir à fonte. |
| `RemovalConfirmation` | `karasu/domain/sync/RemovalConfirmation.kt` | Remoções seguradas até o usuário aprovar (vale para os dois servidores). |
| `OperationLog` | `karasu/domain/operations/OperationLog.kt` | Quando cada coisa mudou neste aparelho: é a data (`updatedAt`) que o payload leva. |
| Tela | `ServerSyncPreferences.kt` | O bloco "Sincronização da biblioteca", "Remoções" e "Downloads", igual nas duas telas. |

### Regras de reconciliação

Obras são sempre casadas por **(source, url)**, nunca por id.

- **Biblioteca**: uma obra nova de qualquer lado entra no outro. Uma obra que saiu de um lado sai do outro (se as
  opções *Enviar remoções da biblioteca* / *Aplicar remoções da biblioteca do servidor* permitirem e, com *Confirmar remoções* ligado, depois da aprovação).
- **Capítulos**: se os dois lados dataram a mudança, a mais nova vence (inclusive marcar como não lido); senão nada
  lido se perde: lido e marcador vencem, e fica a página mais adiante.
- **Categorias**: na primeira sincronização, a união; depois, vence o lado que mudou desde a última sincronização.
- **Fontes mescladas**: união. **Rastreadores**: vence o vínculo que leu mais. **Notas**: a mais nova.
- **Repositórios de extensões**: união. Extensões que o servidor tem e o aparelho não aparecem em
  *Instalar extensões faltantes*, com um botão para instalá-las.

## Configuração

Cada servidor tem sua tela (**Configurações → Yatagarasu** e **Configurações → Servidor Suwayomi**), com o que é só
dele (endereço, login, prateleira do KOReader, tradução) seguido do bloco comum:

| Campo | Para quê |
| --- | --- |
| Testar conexão | Latência, endereço usado (principal/alternativo), nome e versão do servidor. |
| Sincronizar automaticamente | Manual, 6 h, 12 h, diário, semanal. |
| Sincronizar só no Wi-Fi | Restringe o job periódico. |
| Sincronizar agora | Mostra se está rodando e o resumo da última sincronização. |
| Instalar extensões faltantes | Aparece quando o servidor tem extensões que este aparelho não tem. |
| Confirmar remoções / Enviar e aplicar remoções da biblioteca | Ver "Remoções". |
| Preferir downloads CBZ do servidor / Baixar capítulos faltantes pelo servidor | Ver "Downloads". |

| Específico do Suwayomi | |
| --- | --- |
| Endereço principal e alternativo | O principal é tentado primeiro (rede local); o alternativo (Tailscale, VPN, domínio) quando o principal não responde. |
| Usuário / senha | Basic Auth. Em branco se o servidor não tem autenticação. |

### Dois endereços

O app tenta o endereço principal com timeout de conexão de 3 s. Se não conectar (timeout, recusado,
host desconhecido), tenta o alternativo (10 s). Lembra qual respondeu por último e continua nele por
2 minutos antes de testar o principal de novo, para voltar sozinho à rede local sem pagar o timeout em
toda requisição. Um erro HTTP (401, 404, 500) é resposta de um servidor de verdade e **não** troca de
endereço. O estado online/offline é só uma crença alimentada pelas próprias requisições e é zerado a
cada mudança de rede.

## O que o Suwayomi guarda e como

O adaptador usa **somente a API oficial** do Suwayomi-Server (GraphQL em `/api/graphql` e
`GET /api/v1/chapter/{id}/download`); não precisa de servidor modificado.

| Dado | No Suwayomi |
| --- | --- |
| Biblioteca | `inLibrary` da obra (`mangas(condition: {sourceId, url})`, `updateManga`). |
| Categorias | Categorias do servidor (`createCategory`, `updateMangaCategories`); a *Default* do servidor é ignorada. |
| Capítulos | `isRead`, `isBookmarked`, `lastPageRead` (`updateChapter`). |
| Fontes mescladas, rastreadores, notas | Meta da obra: `karasu.mergedSources`, `karasu.tracks`, `karasu.notes` (`setMangaMeta`). |
| Repositórios | `extensionStores` / `addExtensionStore`. |
| Extensões | As que só o aparelho tem são instaladas no servidor (`updateExtension(install)`). |
| Downloads | CBZ pela rota oficial; com *Baixar capítulos faltantes pelo servidor*, o capítulo é enfileirado (`enqueueChapterDownload`) e o app espera até 1 minuto. |
| Backup | Restaurar baixa um backup novo gerado pelo servidor (`createBackup`). O Suwayomi não guarda arquivos `.tachibk` enviados, então "Enviar backup" só aparece para o Yatagarasu. |

O Suwayomi só data a leitura (`lastReadAt`, usada como data da mudança de um capítulo com progresso). Um capítulo
desmarcado no servidor fica sem data, então cai na união: um "não lido" feito no servidor não desfaz um "lido" do
aparelho. Contas de rastreadores não
são sincronizadas pelo Suwayomi.

## Quando sincroniza

- Ao abrir o app e ao fechar o leitor (com atraso para o progresso da última página chegar ao banco).
- Periodicamente, conforme o intervalo de cada servidor.
- *Sincronizar agora*, e ao sair da tela de configurações.

## Remoções

Uma sincronização que encontra algo para remover (obra que saiu da biblioteca, obra que saiu de uma categoria) não
remove nada sozinha quando *Confirmar remoções* está ligado: guarda a lista, avisa por notificação e pergunta
("Remover e sincronizar" / "Agora não"). "Agora não" é lembrado para a mesma lista. A aprovação vale exatamente para
os itens mostrados, e a sincronização seguinte faz esses e só esses. *Enviar remoções da biblioteca* desligado mantém no servidor
o que saiu do aparelho; *Aplicar remoções da biblioteca do servidor* desligado mantém no aparelho o que saiu do servidor.

## Downloads

Com *Preferir downloads CBZ do servidor*, o downloader pede o CBZ a cada servidor configurado, na ordem, antes de ir à
fonte. Um servidor que falhou fica de fora por 30 segundos. O arquivo é salvo como CBZ ou extraído em pasta,
conforme a preferência de downloads do app.

## Testes

- `SyncMergeTest`, `SyncLibraryTest`, `RemovalConfirmationTest`, `OperationLogTest`: regras comuns.
- `ServerSyncApiTest`: o cliente Suwayomi contra um servidor HTTP falso (`FakeServer`), só com as chamadas oficiais.
- `KoreaderApiTest`: o cliente Yatagarasu.

## Fork: sincronização com o upstream e releases

`.github/workflows/upstream_sync_and_release.yml` roda toda segunda-feira (e sob demanda):

1. Faz merge de `clevim/Karasu@master` em `master` (commit de merge, sem force-push). Em conflito, a
   execução falha com a lista de arquivos no resumo, abre/atualiza uma issue e **não altera** o `master`.
2. Roda `./gradlew assembleStandardRelease`, assina e anexa os APKs a uma GitHub Release do fork.

Secrets: usa os mesmos do `build_push.yml` (`SIGNING_KEY`, `ALIAS`, `KEY_STORE_PASSWORD`,
`KEY_PASSWORD`). Sem eles, o build roda mas os APKs ficam só como artefato do workflow, sem Release.
Opcional: `SYNC_PAT` (token com escopos `repo` e `workflow`), necessário apenas se o upstream alterar
arquivos em `.github/workflows`, que o `GITHUB_TOKEN` não pode enviar.

