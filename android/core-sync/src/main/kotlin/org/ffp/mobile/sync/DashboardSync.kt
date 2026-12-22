package org.ffp.mobile.sync

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ffp.mobile.database.TransactionStage
import java.util.Date

/** Read only the active session's aggregates. Never inspect transaction payloads. */
data class DashboardSync(
    val details: String,
    val pending: Int,
    val error: Boolean,
    val running: Boolean,
    val confirmed: Boolean,
    val retry: (() -> Unit)?,
) {
    companion object {
        suspend fun read(context: Context, applicationId: String): DashboardSync? = withContext(Dispatchers.IO) {
            val graph = EntryPointAccessors.fromApplication(context, OutboxEntryPoint::class.java)
            val session = graph.sessions().activeSession() ?: return@withContext null
            val scope = session.scope
            if (scope.applicationId != applicationId) return@withContext null
            val totals = graph.database().outbox().stageCounts(scope.applicationId, scope.accountId)
            fun count(stage: TransactionStage) = totals.firstOrNull { it.stage == stage }?.total ?: 0
            val issues = count(TransactionStage.CONFLICT) + count(TransactionStage.REJECTED)
            val pending = totals.sumOf { it.total } - count(TransactionStage.POSTED) - count(TransactionStage.ACCEPTED) - issues
            val connected = session.transport != null
            val work = if (connected) WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork("ffp-outbox").get() else emptyList()
            val running = work.any { it.state == WorkInfo.State.RUNNING }
            val retrying = work.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
            val last = context.getSharedPreferences("sync-history", Context.MODE_PRIVATE)
                .getLong(scope.toString(), 0L)
            if (graph.sessions().activeSession() !== session) return@withContext null
            val details = buildString {
                if (!connected) appendLine("Submission awaiting commissioning")
                if (retrying) appendLine("Automatic retry pending")
                appendLine("Pending: $pending")
                appendLine("Server received: " + count(TransactionStage.SERVER_RECEIVED))
                appendLine("Conflicts or rejections: $issues")
                append("Last successful check: " + if (last == 0L) "Unavailable" else Date(last).toString())
            }
            DashboardSync(details, pending, issues > 0 || retrying, running,
                connected && last > 0 && (count(TransactionStage.POSTED) + count(TransactionStage.ACCEPTED)) > 0 && pending == 0 && issues == 0,
                if (!connected) null else ({
                    if (graph.sessions().activeSession() === session) OutboxScheduler(context).requestSync()
                }))
        }
    }
}
