# Suwayomi simulado

Um servidor falso, com dados fixos, que fala só o que o Karasu usa para sincronizar. Serve para testar o app **sem** depender do
Suwayomi de verdade: o teste passa quando os dados padronizados chegam ao app e quando o que o app faz chega ao servidor.

```bash
python3 scripts/fake-suwayomi/server.py --port 4600     # só a biblioteca padrão do Python
python3 scripts/fake-suwayomi/selftest.py               # confere os dados padronizados, por HTTP
```

Usuário `karasu`, senha `standard` (opções `--user`, `--password`). Sem credencial, ou com credencial errada, a resposta é 404,
como no servidor de verdade.

## Os dados

`dataset.json` é a fonte única: 3 obras (`Standard Work Alpha`, `Beta`, `Gamma`) com 3, 2 e 4 capítulos (alguns lidos), e as
categorias `Action`, `Drama` e `Server-Only`. O servidor responde com eles e **deriva deles o que o app deve ter depois da
primeira sincronização**.

## Rotas só para teste (sem autenticação)

| Rota | Faz |
|---|---|
| `GET /__expected` | o que o app deve ter após a primeira sincronização (obras, capítulos lidos, categorias por obra) |
| `GET /__state` | o que o servidor guarda agora e o que o app lhe enviou (categorias, vínculos, capítulos, aparelhos, operações) |
| `POST /__reset` | volta aos dados padronizados, como se o servidor tivesse acabado de subir |
| `GET /__health` | `ok`, para esperar o servidor subir |

## Como o app é testado com ele

1. **JVM, sem Android** (`FakeSuwayomiStandardDatasetTest`): o código de sincronização real do app contra o simulador.
   ```bash
   KARASU_FAKE_URL=http://127.0.0.1:4600 ./gradlew :app:testStandardDebugUnitTest --tests '*FakeSuwayomiStandardDatasetTest'
   ```
2. **Emulador Android** (`StandardDatasetEmulatorTest`, em `app/src/androidTest`): o app de verdade, com o banco e a injeção de
   dependências reais. Do emulador o simulador, que roda no anfitrião, está em `10.0.2.2`.
   ```bash
   ./gradlew :app:connectedStandardDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.fakeUrl=http://10.0.2.2:4600
   ```
   O workflow `CI Emulator` faz isso com o KVM do runner do GitHub.

Os dois testes verificam o mesmo: as obras, seus títulos, capítulos e estado de leitura e categorias chegam ao app; uma segunda
sincronização não tem nada a fazer; e uma categoria criada no app, uma obra posta nela e um capítulo lido chegam ao servidor.

## O que ele não faz

Não guarda fontes mescladas, não baixa capítulos, não instala extensões e não tem repositórios de extensões: responde vazio ou
404 a isso. Não substitui o servidor de verdade (para isso há `scripts/live-sync-test.sh`); serve para provar, com dados
conhecidos, que o app recebe e envia o que deve.
