package karasu.domain.koreader.models

import karasu.translation.model.PageTranslation
import karasu.domain.sync.models.RemoteBackupInfo
import kotlinx.serialization.Serializable

@Serializable
data class YatagarasuSuwayomiHealth(
    val configured: Boolean = false,
    val reachable: Boolean = false,
    val version: String = "",
)

@Serializable
data class YatagarasuTranslateHealth(
    val configured: Boolean = false,
    val provider: String = "",
    val model: String = "",
)

@Serializable
data class YatagarasuImageTranslatorHealth(
    val configured: Boolean = false,
    val enabled: Boolean = false,
    val reachable: Boolean = false,
    val mode: String = "",
    val provider: String = "",
    val model: String = "",
) {
    val isActive: Boolean
        get() = configured || enabled || (
            mode.isNotBlank() &&
                !mode.equals("off", ignoreCase = true) &&
                !mode.equals("disabled", ignoreCase = true) &&
                !mode.equals("none", ignoreCase = true)
            )
}

@Serializable
data class YatagarasuHealth(
    val name: String = "yatagarasu",
    val version: String = "1",
    val entries: Int = 0,
    val capabilities: List<String> = emptyList(),
    val suwayomi: YatagarasuSuwayomiHealth = YatagarasuSuwayomiHealth(),
    val translate: YatagarasuTranslateHealth = YatagarasuTranslateHealth(),
    val imageTranslator: YatagarasuImageTranslatorHealth = YatagarasuImageTranslatorHealth(),
)

@Serializable
data class RemoteBackupListResponse(
    val backups: List<RemoteBackupInfo> = emptyList(),
)

@Serializable
data class RemoteSeriesNotes(
    val notes: String = "",
    val glossary: Map<String, String> = emptyMap(),
)

@Serializable
data class RemoteTranslateRequest(
    val fromLang: String,
    val toLang: String,
    val seriesNotes: RemoteSeriesNotes = RemoteSeriesNotes(),
    val pages: Map<String, PageTranslation>,
)

@Serializable
data class RemoteTranslateResponse(
    val pages: Map<String, PageTranslation> = emptyMap(),
    val learned: Map<String, String> = emptyMap(),
)
