package dev.ventry.raschet.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import dev.ventry.raschet.sync.SharedBookTeamHttp.Result
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/** Screen state only. The runtime enrollment owner must provide a repository. */
internal class SharedBookTeamViewModel(private val repository:SharedBookTeamOperations):ViewModel(){
    sealed interface Action {
        data class Change(val value:SharedBookTeamHttp.Change):Action
        data class Cancel(val transfer:UUID):Action
    }
    data class State(val busy:Boolean=false,val overview:SharedBookTeamRepository.Overview?=null,
        val confirm:Action?=null,val retry:Action?=null,val error:SharedBookTeamHttp.Error?=null)
    private val mutable=MutableStateFlow(State())
    val state:StateFlow<State> = mutable.asStateFlow()

    fun refresh(){
        if(mutable.value.busy)return
        mutable.value=State(busy=true)
        viewModelScope.launch{
            val r=withContext(Dispatchers.IO){safe{repository.load()}}
            mutable.value=when(r){
                is Result.Ok->State(overview=r.value)
                is Result.Failed->State(error=r.error)
            }
        }
    }
    fun request(device:UUID){
        val s=mutable.value
        if(s.busy||s.retry!=null||s.overview?.self?.role!=Role.OWNER)return
        val d=s.overview.roster?.devices?.singleOrNull{it.id==device&&!it.revoked} ?:return
        val from=d.role ?:return
        if(from==Role.OWNER)return
        val to=if(from==Role.EDITOR)Role.READER else Role.EDITOR
        mutable.value=s.copy(confirm=Action.Change(SharedBookTeamHttp.Change(UUID.randomUUID(),device,from,to,d.roleVersion)))
    }
    fun requestCancel(transfer:UUID){
        val s=mutable.value
        if(s.busy||s.retry!=null||s.overview?.self?.role!=Role.OWNER)return
        if(s.overview.roster?.invites?.none{it.transfer==transfer&&it.status==SharedBookTeamHttp.InviteStatus.PENDING}!=false)return
        mutable.value=s.copy(confirm=Action.Cancel(transfer))
    }
    fun dismiss(){if(!mutable.value.busy)mutable.value=mutable.value.copy(confirm=null)}
    fun confirm(){mutable.value.confirm?.let(::perform)}
    fun retry(){mutable.value.retry?.let(::perform)}
    private fun <T> safe(block:()->Result<T>):Result<T> =
        try{block()}catch(_:Exception){Result.Failed(SharedBookTeamHttp.Error.INVALID)}
    private fun perform(action:Action){
        val s=mutable.value
        if(s.busy)return
        mutable.value=State(busy=true)
        viewModelScope.launch{
            val result=withContext(Dispatchers.IO){safe{
                when(action){
                    is Action.Change->repository.change(action.value)
                    is Action.Cancel->repository.cancel(action.transfer)
                }
            }}
            if(result is Result.Failed){
                // Ambiguous transport result: keep the exact operation, never create a new UUID.
                mutable.value=State(error=result.error,retry=action.takeIf{result.error==SharedBookTeamHttp.Error.RETRY})
                return@launch
            }
            val fresh=withContext(Dispatchers.IO){safe{repository.load()}}
            mutable.value=when(fresh){
                is Result.Ok->State(overview=fresh.value)
                is Result.Failed->State(error=fresh.error)
            }
        }
    }
}
