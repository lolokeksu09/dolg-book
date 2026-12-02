package dev.ventry.raschet

import android.content.Context
import dev.ventry.raschet.sync.*
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role
import java.security.KeyPair
import java.security.PublicKey
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One explicitly bound in-process session for the isolated integration path.
 * Caller owns ledger/outbox lifetime, trusted enrollment, license and opt-in.
 * No global production registration, JobScheduler scheduling or Activity entry.
 * All session calls are blocking IO; never invoke on main. No network while
 * holding the ledger monitor. Bind before handing the ledger to its UI.
 */
internal class SharedBookSession(
    context:Context,private val ledger:LedgerStore,private val outbox:SharedBookOutbox,
    private val id:SharedBookOutbox.Identity,private val vault:SharedBookSecretVault,
    private val http:SharedBookHttp,private val teamHttp:SharedBookTeamHttp,
    private val recovery:RecoveryVault,private val enabled:()->Boolean
):SharedBookTeamOperations,AutoCloseable {
    private val repository=SharedBookTeamRepository(id,outbox,vault,teamHttp)
    private val authority=SharedBookWriteAuthority(id,outbox,repository,allowed={normal()})
    private val journal=SharedBookRotationJournal(context)
    private val rotation=SharedBookRotation(context,outbox,http,teamHttp)
    private val handoff=SharedBookEpochHandoff(context,outbox,http,teamHttp)
    private val conflict=SharedBookConflictResolver(ledger,outbox,vault,http)
    private val lock=Any()
    @Volatile private var closed=false
    data class SyncState(val running:Boolean=false,val result:SharedBookBackgroundCycle.Result?=null)
    private val mutableSync=MutableStateFlow(SyncState())
    val syncState=mutableSync.asStateFlow()
    init { ledger.bindSharedWriteAuthority(authority) }

    private fun available()=!closed&&enabled()
    private fun normal()=available()&&!journal.hasRequest(id)
    // Drain already-started facade writes before invalidating permission;
    // release ledger monitor before any network call.
    private fun freeze()=synchronized(ledger){authority.invalidate()}
    private fun recover()=SharedBookApplyCoordinator(ledger,outbox).recover(id)
    private fun <T> guarded(block:()->Result<T>):Result<T> = try{block()}
        catch(_:java.security.GeneralSecurityException){Result.Failed(Error.INVALID)}
        catch(_:IllegalArgumentException){Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){Result.Failed(Error.CONFLICT)}
        catch(_:java.io.IOException){Result.Failed(Error.RETRY)}
        catch(_:org.json.JSONException){Result.Failed(Error.INVALID)}
        catch(_:android.database.sqlite.SQLiteException){Result.Failed(Error.INVALID)}

    /** Refresh is explicit; permission is never granted by an optimistic UI state.
     * Close/disable/freeze leaves no permission to write. */
    fun refreshAccess():Result<SharedBookTeamHttp.Self> = synchronized(lock){
        freeze()
        guarded{
            if(!normal())return@guarded Result.Failed(Error.DENIED)
            recover()
            val result=authority.refresh()
            if(!normal()){freeze();return@guarded Result.Failed(Error.DENIED)}
            result
        }
    }

    /** Access check + at most one snapshot request. Readers never queue or upload.
     * Permission remains frozen after any cycle; UI must refresh before editing. */
    fun sync(stopped:()->Boolean={false}):SharedBookBackgroundCycle.Result=synchronized(lock){
        mutableSync.value=SyncState(running=true)
        val result=try{syncInternal(stopped)}catch(_:Exception){SharedBookBackgroundCycle.Result.NEEDS_REVIEW}
        mutableSync.value=SyncState(result=result)
        result
    }
    private fun syncInternal(stopped:()->Boolean):SharedBookBackgroundCycle.Result=synchronized(lock){
        freeze()
        if(!available())return@synchronized SharedBookBackgroundCycle.Result.DISABLED
        if(journal.hasRequest(id))return@synchronized SharedBookBackgroundCycle.Result.NEEDS_REVIEW
        if(stopped())return@synchronized SharedBookBackgroundCycle.Result.STOPPED
        try{
            recover()
            val self=when(val r=repository.currentSelf()){
                is Result.Ok->r.value
                is Result.Failed->return@synchronized when(r.error){
                    Error.RETRY->SharedBookBackgroundCycle.Result.RETRY
                    Error.DENIED->SharedBookBackgroundCycle.Result.ACCESS_DENIED
                    Error.CONFLICT->SharedBookBackgroundCycle.Result.NEEDS_REVIEW
                    Error.INVALID,Error.TLS->SharedBookBackgroundCycle.Result.INVALID_RESPONSE
                }
            }
            SharedBookBackgroundCycle(ledger,outbox,vault,http,recovery).run(id,
                {normal()},stopped,self.role!=Role.READER)
        }catch(_:Exception){SharedBookBackgroundCycle.Result.NEEDS_REVIEW}
    }

    // Route existing TeamViewModel through the same serialization boundary.
    override fun load():Result<SharedBookTeamRepository.Overview> = synchronized(lock){
        freeze()
        guarded{if(!normal())Result.Failed(Error.DENIED) else {recover();repository.load()}}
    }
    override fun change(value:SharedBookTeamHttp.Change):Result<Unit> = synchronized(lock){
        freeze()
        guarded{if(!normal())Result.Failed(Error.DENIED) else {recover();repository.change(value)}}
    }
    override fun cancel(transfer:UUID):Result<Unit> = synchronized(lock){
        freeze()
        guarded{if(!normal())Result.Failed(Error.DENIED) else {recover();repository.cancel(transfer)}}
    }

    fun reviewConflict():SharedBookConflictResolver.Result=synchronized(lock){
        freeze()
        if(!normal())return@synchronized SharedBookConflictResolver.Result.NotReady
        try{
            recover()
            conflict.review(id)
        }catch(_:Exception){SharedBookConflictResolver.Result.NotReady}
    }
    fun confirmConflict(review:SharedBookConflictResolver.Result.Ready):Result<IntArray> = synchronized(lock){
        freeze()
        guarded{
            if(!normal()||review.id!=id)return@guarded Result.Failed(Error.DENIED)
            recover()
            val self=when(val r=repository.currentSelf()){
                is Result.Ok->r.value
                is Result.Failed->return@guarded r
            }
            if(self.role==Role.READER||self.revision!=review.remoteBinding.acceptedRevision)
                return@guarded Result.Failed(Error.CONFLICT)
            if(!normal())return@guarded Result.Failed(Error.DENIED)
            Result.Ok(conflict.confirm(review,recovery))
        }
    }

    fun prepareRotation(signing:KeyPair,recipients:Map<UUID,PublicKey>,revoke:UUID?):Result<SharedBookCipher.Binding> = synchronized(lock){
        freeze()
        guarded{
            if(!normal())return@guarded Result.Failed(Error.DENIED)
            recover()
            val canonical=SharedBookGuardedApply.captureBytes(ledger)
            try{rotation.prepare(id,canonical,signing,recipients,revoke)}
            finally{canonical.fill(0)}
        }
    }
    fun submitRotation():SharedBookHttp.Upload=synchronized(lock){
        freeze()
        if(!available()||!journal.hasRequest(id))SharedBookHttp.Upload.AccessDenied
        else rotation.submit(id)
    }
    fun finishOwnerRotation():Result<SharedBookOutbox.State> = synchronized(lock){
        freeze()
        guarded{if(!available()||!journal.hasRequest(id))Result.Failed(Error.DENIED) else handoff.owner(id)}
    }
    fun receiveRotation(owner:UUID,trustedOwner:PublicKey,recipient:KeyPair):Result<SharedBookOutbox.State> = synchronized(lock){
        freeze()
        guarded{
            if(!normal())return@guarded Result.Failed(Error.DENIED)
            recover()
            when(val staged=rotation.receive(id,owner,trustedOwner,recipient)){
                is Result.Failed->staged
                is Result.Ok->if(!normal())Result.Failed(Error.DENIED)
                    else handoff.member(id,staged.value.binding.epoch)
            }
        }
    }

    override fun close()=synchronized(lock){
        closed=true
        freeze()
        // Caller still owns databases; never unbind a shared book into standalone.
    }
}
