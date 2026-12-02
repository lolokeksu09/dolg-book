package dev.ventry.raschet.sync

import android.os.SystemClock
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error

/**
 * In-process write permission for an explicitly enrolled store. Default is deny.
 * Refresh on IO, never from a SQLite transaction. Temporary permission is not an
 * offline authorization contract: server remains authoritative at upload.
 * No permission persisted across process death. Runtime must bind every writer
 * before exposure and keep enrollment state independently durable.
 */
internal class SharedBookWriteAuthority(
    private val id:SharedBookOutbox.Identity,
    private val outbox:SharedBookOutbox,
    private val repository:SharedBookTeamRepository,
    private val allowed:()->Boolean = {true},
    private val clock:()->Long = SystemClock::elapsedRealtime
) {
    companion object { const val MAX_AGE_MS=60_000L }
    private data class Grant(val role:Role,val epoch:Long,val expires:Long)
    private var grant:Grant?=null
    private var generation=0L
    class Denied:IllegalArgumentException("Изменения недоступны. Проверьте права доступа к общей книге.")

    @Synchronized fun invalidate(){generation++;grant=null}

    /** An older response cannot resurrect a role after invalidation/new refresh. */
    fun refresh():Result<SharedBookTeamHttp.Self>{
        val request=synchronized(this){invalidate();generation}
        val started=clock()
        val r=try{repository.currentSelf()}catch(_:Exception){Result.Failed(Error.INVALID)}
        synchronized(this){
            if(request!=generation||!allowed())return Result.Failed(Error.CONFLICT)
            if(r is Result.Ok){
                val self=r.value
                val state=outbox.state(id)
                if(self.device!=id.device||state==null||self.epoch!=state.epoch||
                    self.revision<state.revision||outbox.intent(id)!=null||
                    clock()<started||clock()-started>=MAX_AGE_MS)return Result.Failed(Error.CONFLICT)
                grant=Grant(self.role,self.epoch,started+MAX_AGE_MS)
            }
        }
        return r
    }

    /** Called under LedgerStore's existing synchronized write boundary.
     * No network, no optimistic or persisted role. */
    @Synchronized fun requireWrite(){
        val g=grant?:throw Denied()
        val now=clock()
        val state=outbox.state(id)
        if(!allowed()||g.role==Role.READER||now>=g.expires||now<g.expires-MAX_AGE_MS||
            state==null||state.epoch!=g.epoch||outbox.intent(id)!=null)throw Denied()
    }
}
