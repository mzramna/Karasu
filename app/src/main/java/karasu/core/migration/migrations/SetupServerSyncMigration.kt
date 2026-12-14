package karasu.core.migration.migrations

import android.app.Application
import eu.kanade.tachiyomi.data.sync.ServerSyncJob
import karasu.core.migration.Migration
import karasu.core.migration.MigrationContext

/**
 * Re-registers the library sync of every server (Yatagarasu, Suwayomi) on every start, cancels it for a server that
 * is switched off, and — when an interval is set — syncs once now, so opening the app picks up what changed elsewhere.
 */
class SetupServerSyncMigration : Migration {
    override val version: Float = Migration.ALWAYS

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        val context = migrationContext.get<Application>() ?: return false
        ServerSyncJob.setupTasks(context)
        ServerSyncJob.startIfAutomatic(context)
        return true
    }
}
