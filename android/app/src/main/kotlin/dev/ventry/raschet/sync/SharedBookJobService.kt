package dev.ventry.raschet.sync

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import dev.ventry.raschet.SharedBookBackgroundCycle
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reusable, unregistered JobService adapter. A future authenticated entry point
 * must implement cheap opt-in state and the fixed identity/transport factory.
 * Never declare this abstract class in the manifest.
 */
internal abstract class SharedBookJobService:JobService() {
    private class Active(val params:JobParameters,val canceled:AtomicBoolean=AtomicBoolean(false))
    private val active=HashMap<Int,Active>()
    private val executor=Executors.newSingleThreadExecutor()
    protected abstract fun optedIn():Boolean
    /** Capture the exact session at job start, not after queued work begins. */
    protected abstract fun task():((()->Boolean)->SharedBookBackgroundCycle.Result)?

    final override fun onStartJob(params:JobParameters):Boolean {
        if(!optedIn())return false
        if(params.jobId!=SharedBookJobPlan.PERIODIC_ID && params.jobId!=SharedBookJobPlan.CHANGE_ID)return false
        val work=task() ?:return false
        val run=Active(params)
        active.put(params.jobId,run)?.canceled?.set(true)
        executor.execute {
            val result=try {
                if(run.canceled.get()) SharedBookBackgroundCycle.Result.STOPPED
                else work { run.canceled.get() }
            } catch(_:Exception) {
                // Unknown storage/config failures require inspection, not an unbounded retry loop.
                SharedBookBackgroundCycle.Result.NEEDS_REVIEW
            }
            Handler(mainLooper).post {
                if(active[params.jobId]===run && !run.canceled.get()) {
                    active.remove(params.jobId)
                    jobFinished(params,result.retry && optedIn())
                }
            }
        }
        return true
    }
    final override fun onStopJob(params:JobParameters):Boolean {
        val run=active[params.jobId]
        if(run!=null && run.params===params) {
            run.canceled.set(true)
            active.remove(params.jobId)
        }
        return optedIn()
    }
    override fun onDestroy() {
        active.values.forEach { it.canceled.set(true) }
        active.clear()
        executor.shutdown()
        super.onDestroy()
    }
}
