package karasu.domain.sync

/** Every server the library can be synced with, in the order the app tries them (downloads, backups). */
class SyncServers(private val servers: List<SyncServer>) {

    fun all(): List<SyncServer> = servers

    /** The servers with an address and library sync switched on. */
    fun usable(): List<SyncServer> = servers.filter { it.settings.isUsable() }

    /** The servers with an address, whether or not library sync is on. */
    fun configured(): List<SyncServer> = servers.filter { it.settings.isConfigured() }

    fun anyUsable(): Boolean = servers.any { it.settings.isUsable() }

    operator fun get(kind: SyncServerKind): SyncServer = servers.first { it.kind == kind }
}
