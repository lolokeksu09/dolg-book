package dev.ventry.raschet.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.ventry.raschet.SharedBookSession
import dev.ventry.raschet.SharedBookConflictResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI state does not grant writes. Runtime session remains the sole authority. */
internal class SharedBookControlViewModel(private val session:SharedBookSession):ViewModel(){
    enum class Notice { ACCESS_CHECKED, ACCESS_DENIED, RETRY, INVALID, CONFLICT_MANUAL,
        CONFLICT_UNAVAILABLE, MERGED }
    data class Preview(val clients:Int,val operations:Int)
    data class State(val busy:Boolean=false,val notice:Notice?=null,val role:SharedBookTeamHttp.Role?=null,
        val preview:Preview?=null)
    private val mutable=MutableStateFlow(State())
    val state=mutable.asStateFlow()
    val syncState=session.syncState
    private var reviewed:SharedBookConflictResolver.Result.Ready?=null
    private fun start(block:()->State){
        if(mutable.value.busy||session.syncState.value.running)return
        reviewed=null
        mutable.value=State(busy=true)
        viewModelScope.launch{
            val result=withContext(Dispatchers.IO){
                try{block()}catch(_:Exception){State(notice=Notice.INVALID)}
            }
            mutable.value=result
        }
    }
    fun sync()=start{session.sync();State()}
    fun refreshAccess()=start{
        when(val r=session.refreshAccess()){
            is SharedBookTeamHttp.Result.Ok->State(notice=Notice.ACCESS_CHECKED,role=r.value.role)
            is SharedBookTeamHttp.Result.Failed->State(notice=notice(r.error))
        }
    }
    fun reviewConflict()=start{
        when(val r=session.reviewConflict()){
            is SharedBookConflictResolver.Result.Ready->{
                reviewed=r
                State(preview=Preview(r.clients,r.operations))
            }
            is SharedBookConflictResolver.Result.Manual->State(notice=Notice.CONFLICT_MANUAL)
            SharedBookConflictResolver.Result.Retry->State(notice=Notice.RETRY)
            SharedBookConflictResolver.Result.AccessDenied->State(notice=Notice.ACCESS_DENIED)
            else->State(notice=Notice.CONFLICT_UNAVAILABLE)
        }
    }
    fun dismissConflict(){
        if(mutable.value.busy)return
        reviewed=null;mutable.value=State()
    }
    fun confirmConflict(){
        val review=reviewed ?:return
        start{
            when(val r=session.confirmConflict(review)){
                is SharedBookTeamHttp.Result.Ok->State(notice=Notice.MERGED)
                is SharedBookTeamHttp.Result.Failed->State(notice=notice(r.error))
            }
        }
    }
    private fun notice(error:SharedBookTeamHttp.Error)=when(error){
        SharedBookTeamHttp.Error.DENIED->Notice.ACCESS_DENIED
        SharedBookTeamHttp.Error.RETRY->Notice.RETRY
        SharedBookTeamHttp.Error.CONFLICT->Notice.CONFLICT_UNAVAILABLE
        SharedBookTeamHttp.Error.TLS,SharedBookTeamHttp.Error.INVALID->Notice.INVALID
    }
}
