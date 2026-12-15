package com.gavinsilas.messagehub.agent

import android.content.Context
import android.provider.Telephony
import androidx.work.*
import java.util.concurrent.TimeUnit

private const val WATCH = "inbox-change"

// One-shot content triggers. No message data in WorkManager, only a request to rescan.
internal fun Agent.watchInbox(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
    val work = WorkManager.getInstance(context)
    if (!sms.active) {
        work.cancelUniqueWork(WATCH)
        work.cancelUniqueWork("new-sms")
        return
    }
    val triggers = Constraints.Builder()
        .addContentUriTrigger(Telephony.Sms.CONTENT_URI, true)
        .setTriggerContentUpdateDelay(2, TimeUnit.SECONDS)
        .setTriggerContentMaxDelay(10, TimeUnit.SECONDS)
    if (rich.confirmed) {
        triggers.addContentUriTrigger(Telephony.Mms.CONTENT_URI, true)
            .addContentUriTrigger(Telephony.MmsSms.CONTENT_URI, true)
    }
    val request = OneTimeWorkRequestBuilder<InboxChange>().setConstraints(triggers.build()).build()
    work.enqueueUniqueWork(WATCH, policy, request)
}

// Two coalesced follow-ups for a late provider row. Never schedule from a scan.
internal fun Agent.recheckImages() {
    for (seconds in listOf(45L,180L)) {
        val job = OneTimeWorkRequestBuilder<AgentWorker>()
            .setInitialDelay(seconds,TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("image-recheck-$seconds", ExistingWorkPolicy.KEEP,job)
    }
}

class InboxChange(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val agent = Agent.get(applicationContext)
        if (agent.sms.active) {
            agent.watchInbox(ExistingWorkPolicy.APPEND_OR_REPLACE)
            agent.sms.wake()
        }
        return Result.success()
    }
}
