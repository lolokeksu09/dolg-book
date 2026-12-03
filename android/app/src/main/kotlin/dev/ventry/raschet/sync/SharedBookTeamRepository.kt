package dev.ventry.raschet.sync

import java.util.UUID
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Error
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/** Shared UI boundary: session may serialize these operations with financial sync. */
internal interface SharedBookTeamOperations {
    fun load():Result<SharedBookTeamRepository.Overview>
    fun change(value:SharedBookTeamHttp.Change):Result<Unit>
    fun cancel(transfer:UUID):Result<Unit>
}

/** Device identity is enrolled by a trusted caller. No tokens escape this boundary. */
internal class SharedBookTeamRepository(
    private val id:SharedBookOutbox.Identity,private val outbox:SharedBookOutbox,
    private val vault:SharedBookSecretVault,private val http:SharedBookTeamHttp
):SharedBookTeamOperations {
    data class Overview(val self:SharedBookTeamHttp.Self,val roster:SharedBookTeamHttp.Roster?,
        val events:List<SharedBookTeamHttp.Event>)
    private fun <T> session(action:(ByteArray,SharedBookTeamHttp.Self)->Result<T>):Result<T>{
        val state=outbox.state(id) ?:return Result.Failed(Error.DENIED)
        if(outbox.intent(id)!=null)return Result.Failed(Error.CONFLICT)
        val secret=try{vault.read(SharedBookSecretVault.Identity(id.book,id.device,state.epoch))}
            catch(_:Exception){null} ?:return Result.Failed(Error.DENIED)
        secret.use{
            val self=when(val r=http.self(id.book,it.deviceToken)){
                is Result.Ok->r.value
                is Result.Failed->return r
            }
            if(self.device!=id.device||self.epoch!=state.epoch||self.revision<state.revision)
                return Result.Failed(Error.CONFLICT)
            if(outbox.state(id)!=state||outbox.intent(id)!=null)return Result.Failed(Error.CONFLICT)
            return action(it.deviceToken,self)
        }
    }
    fun currentSelf():Result<SharedBookTeamHttp.Self> = session{_,self->Result.Ok(self)}
    override fun load():Result<Overview> = session{token,self->
        if(self.role!=Role.OWNER)Result.Ok(Overview(self,null,emptyList()))
        else when(val r=http.roster(id.book,token)){
            is Result.Failed->r
            is Result.Ok->{
                if(r.value.epoch!=self.epoch||r.value.revision<self.revision||
                    r.value.devices.none{it.id==self.device&&it.role==Role.OWNER&&!it.revoked})
                    Result.Failed(Error.CONFLICT)
                else when(val a=http.audit(id.book,token)){
                    is Result.Failed->a
                    is Result.Ok->Result.Ok(Overview(self,r.value,a.value))
                }
            }
        }
    }
    override fun change(value:SharedBookTeamHttp.Change):Result<Unit> = session{token,self->
        if(self.role!=Role.OWNER||value.device==self.device)Result.Failed(Error.DENIED)
        else http.change(id.book,token,value)
    }
    override fun cancel(transfer:UUID):Result<Unit> = session{token,self->
        if(self.role!=Role.OWNER)Result.Failed(Error.DENIED)
        else http.cancel(id.book,token,transfer)
    }
}
