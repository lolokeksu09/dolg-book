package dev.ventry.raschet.sync

import android.app.job.JobInfo
import android.content.ComponentName
import java.util.concurrent.TimeUnit

/**
 * Unregistered scheduler policy. The future opt-in owner supplies the actual
 * JobService component; no identity, credential or ledger data in job extras.
 */
internal object SharedBookJobPlan {
    const val PERIODIC_ID=9434
    const val CHANGE_ID=9435
    val INTERVAL=TimeUnit.MINUTES.toMillis(30)
    val BACKOFF=TimeUnit.MINUTES.toMillis(2)
    fun build(service:ComponentName,periodic:Boolean,allowMetered:Boolean=false,persisted:Boolean=true):JobInfo {
        val builder=JobInfo.Builder(if(periodic) PERIODIC_ID else CHANGE_ID,service)
            .setRequiredNetworkType(if(allowMetered) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresBatteryNotLow(true)
            .setPersisted(persisted)
            .setBackoffCriteria(BACKOFF,JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        if(periodic) builder.setPeriodic(INTERVAL)
        // One-shot job is eligible as soon as the network/battery constraints are satisfied.
        return builder.build()
    }
}
