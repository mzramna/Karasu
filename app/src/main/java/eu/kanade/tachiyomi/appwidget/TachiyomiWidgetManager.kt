package eu.kanade.tachiyomi.appwidget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetManager
import co.touchlab.kermit.Logger

class TachiyomiWidgetManager {

    suspend fun Context.init() {
        ignoringSecurityException {
            val manager = GlanceAppWidgetManager(this)
            if (manager.getGlanceIds(UpdatesGridGlanceWidget::class.java).isNotEmpty()) {
                UpdatesGridGlanceWidget().loadData()
            }
        }
        refreshReleases()
    }

    /**
     * Redraws the release widget if one is on the home screen.
     *
     * Called after a library update as well as at startup: an update is the only thing that
     * moves a release estimate, and a calendar widget showing yesterday's guess is worse than
     * one that is a few seconds late.
     */
    suspend fun Context.refreshReleases() {
        ignoringSecurityException {
            val manager = GlanceAppWidgetManager(this)
            if (manager.getGlanceIds(ReleasesGlanceWidget::class.java).isNotEmpty()) {
                ReleasesGlanceWidget().loadData()
            }
        }
    }

    /** A widget that cannot be redrawn must never take the app down with it. */
    private inline fun ignoringSecurityException(block: () -> Unit) {
        try {
            block()
        } catch (e: SecurityException) {
            Logger.e(e) { "Unable to refresh a home screen widget" }
        }
    }
}
