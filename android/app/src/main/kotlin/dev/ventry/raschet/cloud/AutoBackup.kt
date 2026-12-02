package dev.ventry.raschet.cloud

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import dev.ventry.raschet.BuildConfig
import dev.ventry.raschet.LedgerStore
import dev.ventry.raschet.license.LicenseManager
import dev.ventry.raschet.license.hex
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Production entry point. Never accepts an alternate credential, server or database. */
internal object AutoBackup {
    const val JOB=9433
    data class Status(val enabled:Boolean,val detail:String,val last:Long)
    private val engine=AutoBackupEngine(
        credential={c->LicenseManager.cloudCredential(c)},
        list={c,access->CloudBackupClient.list(c,access)},
        put={c,slot,version,data,access->CloudBackupClient.put(c,slot,version,data,access)},
        snapshot={app->LedgerStore(app).use{CloudBookService.snapshot(it)}}
    )
    fun status(c:Context):Status=engine.status(c,BuildConfig.LICENSE_PUBLIC_PROFILE)
    fun disable(c:Context)=engine.disable(c)
    fun enable(app:Application,ledger:LedgerStore,expected:String?,password:CharArray){
        require(BuildConfig.LICENSE_PUBLIC_PROFILE)
        engine.enable(app,ledger,expected,password)
    }
    fun run(app:Application,stopped:()->Boolean){
        if(BuildConfig.LICENSE_PUBLIC_PROFILE)engine.run(app,stopped)
    }
}

/** Shared worker path. The staging instrumentation harness supplies only isolated inputs;
 * production callers go through the fixed AutoBackup entry point. */
internal class AutoBackupEngine(
    private val credential:(Context)->LicenseManager.CloudCredential,
    private val list:(Context,LicenseManager.CloudCredential)->List<CloudSlot>,
    private val put:(Context,Int,String?,ByteArray,LicenseManager.CloudCredential)->CloudSlot,
    private val snapshot:(Application)->ByteArray
) {
    private val lock=Any()
    private fun prefs(c:Context)=c.getSharedPreferences("raschet_cloud_auto",Context.MODE_PRIVATE)
    fun status(c:Context,repair:Boolean=true):AutoBackup.Status=synchronized(lock){
        val vault=AutoBackupVault(c)
        if(repair && vault.exists() && scheduler(c).getPendingJob(AutoBackup.JOB)==null){
            // A force-stop or OS cleanup may remove a job without removing the opt-in.
            // Never enable from preferences alone and never touch a remote slot here.
            val config=runCatching{vault.read()}.getOrNull()
            if(config==null){
                stop(c,"Ключ автокопирования недоступен. Настройте заново.")
            }else{
                try{
                    val restored=runCatching{schedule(c)}.getOrDefault(false)
                    detail(c,if(restored)"Расписание автокопирования восстановлено."
                        else "Не удалось восстановить расписание. Откройте настройки позже или настройте заново.")
                }finally{config.clear()}
            }
        }
        AutoBackup.Status(vault.exists(),prefs(c).getString("detail","Не настроено").orEmpty(),
            prefs(c).getLong("last",0))
    }
    private fun detail(c:Context,text:String,success:Boolean=false){
        val edit=prefs(c).edit().putString("detail",text)
        if(success)edit.putLong("last",System.currentTimeMillis())
        edit.apply()
    }
    private fun hash(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b).hex()
    private fun binding(c:LicenseManager.CloudCredential)=hash((c.installation+":"+c.refresh).toByteArray(Charsets.UTF_8))
    private fun scheduler(c:Context)=checkNotNull(c.getSystemService(JobScheduler::class.java))
    private fun schedule(c:Context):Boolean=scheduler(c).schedule(JobInfo.Builder(AutoBackup.JOB,ComponentName(c,CloudBackupJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
        .setRequiresBatteryNotLow(true)
        .setPersisted(true)
        .setPeriodic(TimeUnit.HOURS.toMillis(24))
        .build())==JobScheduler.RESULT_SUCCESS
    private fun stop(c:Context,message:String){
        scheduler(c).cancel(AutoBackup.JOB)
        AutoBackupVault(c).clear()
        detail(c,message)
    }
    fun disable(c:Context)=synchronized(lock){stop(c,"Автокопирование выключено. Копия в облаке сохранена.")}
    fun enable(app:Application,ledger:LedgerStore,expected:String?,password:CharArray)=synchronized(lock){
        require(!AutoBackupVault(app).exists()){"Сначала выключите прежнее автокопирование."}
        val credential=credential(app)
        val plain=CloudBookService.snapshot(ledger)
        try{
            val digest=hash(plain)
            val encrypted=CloudCipher.encrypt(plain,password)
            val slot=try{put(app,AutoBackupPolicy.SLOT,expected,encrypted,credential)}finally{encrypted.fill(0)}
            val vault=AutoBackupVault(app)
            try{
                vault.write(AutoBackupVault.Config(binding(credential),slot.version,digest,password))
                if(!schedule(app))throw IllegalStateException("JobScheduler rejected backup")
            }catch(_:Exception){
                runCatching{stop(app,"Автокопирование не настроено. Первая копия сохранена.")}
                throw IllegalArgumentException("Первая копия сохранена, но не удалось включить автокопирование.")
            }
            detail(app,"Ежедневное автокопирование включено",true)
        }finally{plain.fill(0)}
    }
    fun run(app:Application,stopped:()->Boolean)=synchronized(lock){
        if(stopped())return@synchronized
        val vault=AutoBackupVault(app)
        if(!vault.exists())return@synchronized
        val config=try{vault.read()}catch(_:Exception){
            stop(app,"Ключ автокопирования недоступен. Настройте заново.");return@synchronized
        }?:return@synchronized
        try{
            val credential=credential(app)
            if(binding(credential)!=config.binding){
                stop(app,"Привязка лицензии изменилась. Настройте автокопирование заново.");return@synchronized
            }
            val remote=list(app,credential).firstOrNull{it.slot==AutoBackupPolicy.SLOT}
            if(remote?.version!=config.version){
                stop(app,"Слот 3 изменён. Автокопирование остановлено, копии сохранены.");return@synchronized
            }
            if(stopped())return@synchronized
            val plain=snapshot(app)
            try{
                val digest=hash(plain)
                when(AutoBackupPolicy.decide(config.binding,binding(credential),config.version,remote?.version,config.hash,digest)){
                    AutoBackupPolicy.Action.STOP -> stop(app,"Привязка или слот изменились. Настройте заново.")
                    AutoBackupPolicy.Action.SKIP -> detail(app,"Книга не изменилась; прежняя копия актуальна.")
                    AutoBackupPolicy.Action.UPLOAD -> {
                        if(stopped())return@synchronized
                        val encrypted=CloudCipher.encrypt(plain,config.password)
                        try{
                            if(stopped())return@synchronized
                            // Use the very credential and CAS version used for the list, never a new account.
                            val saved=put(app,AutoBackupPolicy.SLOT,config.version,encrypted,credential)
                            vault.write(AutoBackupVault.Config(config.binding,saved.version,digest,config.password))
                            detail(app,"Автоматическая копия сохранена",true)
                        }finally{encrypted.fill(0)}
                    }
                }
            }finally{plain.fill(0)}
        }catch(_:CloudSnapshotTooLarge){
            // Serialization failed before encryption or PUT: retain the acknowledged cloud slot.
            detail(app,"Книга превышает лимит облака. Предыдущая копия сохранена; используйте JSON-экспорт.")
        }catch(_:Exception){
            // A lost response may have committed; next list must still match the old CAS version.
            // Never guess or retry against a newly observed version.
            detail(app,"Не удалось обновить автокопию. Следующая проверка — при доступной сети.")
        }finally{config.clear()}
    }
}
