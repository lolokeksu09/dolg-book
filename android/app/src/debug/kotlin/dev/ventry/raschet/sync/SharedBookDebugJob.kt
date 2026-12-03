package dev.ventry.raschet.sync

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import dev.ventry.raschet.SharedBookBackgroundCycle
import dev.ventry.raschet.SharedBookSession
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only platform adapter. No durable license/enrollment factory exists yet,
 * so jobs are intentionally NOT persisted across reboot and never create a session.
 * The explicitly installed isolated acceptance session is owned by its caller.
 */
internal object SharedBookDebugJobs{
    private class Binding(val session:SharedBookSession,val scheduler:JobScheduler,val component:ComponentName,
        val metered:Boolean,val active:AtomicBoolean=AtomicBoolean(true))
    private var binding:Binding?=null
    @Synchronized fun attach(context:Context,session:SharedBookSession,allowMetered:Boolean=false):AutoCloseable{
        check(binding==null){"Debug sync session already installed."}
        val app=context.applicationContext
        val scheduler=checkNotNull(app.getSystemService(JobScheduler::class.java))
        val current=Binding(session,scheduler,ComponentName(app,SharedBookDebugJob::class.java),allowMetered)
        binding=current
        return AutoCloseable{
            synchronized(this){
                if(binding===current){
                    current.active.set(false)
                    current.scheduler.cancel(SharedBookJobPlan.PERIODIC_ID)
                    current.scheduler.cancel(SharedBookJobPlan.CHANGE_ID)
                    binding=null
                }
            }
        }
    }
    @Synchronized fun schedule(periodic:Boolean):Boolean{
        val b=binding?:return false
        if(!b.active.get())return false
        val id=if(periodic)SharedBookJobPlan.PERIODIC_ID else SharedBookJobPlan.CHANGE_ID
        b.scheduler.getPendingJob(id)?.let{return it.service==b.component&&!it.isPersisted}
        return b.scheduler.schedule(SharedBookJobPlan.build(b.component,periodic,b.metered,persisted=false))==JobScheduler.RESULT_SUCCESS
    }
    @Synchronized fun enabled()=binding?.active?.get()==true
    @Synchronized fun task():((()->Boolean)->SharedBookBackgroundCycle.Result)?{
        val b=binding?:return null
        return {stopped->
            if(!b.active.get())SharedBookBackgroundCycle.Result.DISABLED
            else b.session.sync{stopped()||!b.active.get()}
        }
    }
}
internal class SharedBookDebugJob:SharedBookJobService(){
    override fun optedIn()=SharedBookDebugJobs.enabled()
    override fun task()=SharedBookDebugJobs.task()
}
