package eu.kanade.tachiyomi.ui.more

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import eu.kanade.tachiyomi.data.sync.ServerSyncJob
import eu.kanade.tachiyomi.util.system.materialAlertDialog
import karasu.domain.sync.RemovalConfirmation
import karasu.domain.sync.SyncServerKind
import karasu.domain.sync.models.PlannedRemoval
import karasu.domain.sync.models.RemovalKind
import karasu.domain.sync.models.RemovalSide
import karasu.domain.sync.models.groupRemovals
import karasu.i18n.MR
import karasu.util.lang.getString

/**
 * Asks whether the removals a sync found should really be done. Nothing has been removed when this is shown: "Remove"
 * lets exactly the listed removals through on the next sync, "Not now" leaves them (and does not ask about the same list
 * again).
 */
object SyncRemovalsDialog {

    fun show(activity: Activity, kind: SyncServerKind, confirmation: RemovalConfirmation): AlertDialog? {
        val pending = confirmation.pending()
        if (pending.isEmpty()) return null
        return activity.materialAlertDialog()
            .setTitle(activity.getString(MR.strings.suwayomi_removals_title) + " · " + kind.displayName)
            .setMessage(message(activity, pending))
            .setPositiveButton(activity.getString(MR.strings.suwayomi_removals_confirm)) { _, _ ->
                confirmation.approve()
                ServerSyncJob.startNow(activity.applicationContext, kind)
            }
            .setNegativeButton(activity.getString(MR.strings.suwayomi_removals_decline)) { _, _ -> confirmation.decline() }
            .setOnCancelListener { confirmation.decline() }
            .show()
    }

    private fun message(activity: Activity, removals: List<PlannedRemoval>): String = buildString {
        appendLine(activity.getString(MR.strings.suwayomi_removals_message, removals.size))
        val groups = groupRemovals(removals)
        for (side in RemovalSide.values()) {
            val ofSide = groups.filter { it.side == side }
            if (ofSide.isEmpty()) continue
            appendLine()
            appendLine(
                activity.getString(
                    if (side == RemovalSide.THIS_DEVICE) MR.strings.suwayomi_removals_here else MR.strings.suwayomi_removals_server,
                ),
            )
            for (group in ofSide) {
                append("• ").append(activity.getString(kindName(group.kind), group.count))
                append(": ").append(group.examples.joinToString("; "))
                if (group.count > group.examples.size) {
                    append(" ").append(activity.getString(MR.strings.suwayomi_removals_more, group.count - group.examples.size))
                }
                appendLine()
            }
        }
    }.trimEnd()

    private fun kindName(kind: RemovalKind) = when (kind) {
        RemovalKind.LIBRARY_WORK -> MR.strings.suwayomi_removal_kind_library
        RemovalKind.CATEGORY_LINK -> MR.strings.suwayomi_removal_kind_category
    }
}
