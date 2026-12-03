package dev.ventry.raschet.sync

import android.content.Context
import dev.ventry.raschet.license.LicenseManager
import java.util.UUID

/**
 * Local continuity guard, NOT a server-issued book entitlement.
 * Trusted enrollment owner supplies the exact binding; no automatic adoption
 * of the current license, no reuse of license refresh secrets as book credentials.
 * Durable authenticated binding and server-side provisioning remain separate gates.
 */
internal class SharedBookLicenseGate(
    val binding:Binding,private val verified:()->LicenseManager.SharedIdentity?
){
    data class Binding(val book:UUID,val device:UUID,val installation:UUID,val subscription:UUID){
        init{require(listOf(book,device,installation,subscription).none{it==UUID(0,0)})}
    }
    enum class Mode { UNVERIFIED, EXISTING_READ, ACTIVE }
    fun mode():Mode=try{
        val current=verified()
        when{
            current==null||current.installation!=binding.installation.toString()||
                current.subscription!=binding.subscription.toString()->Mode.UNVERIFIED
            current.active->Mode.ACTIVE
            else->Mode.EXISTING_READ
        }
    }catch(_:Exception){Mode.UNVERIFIED}
    fun matches(id:SharedBookOutbox.Identity)=binding.book==id.book&&binding.device==id.device
    companion object{
        fun fromVerifiedLicense(context:Context,binding:Binding):SharedBookLicenseGate {
            val app=context.applicationContext
            return SharedBookLicenseGate(binding){LicenseManager.sharedIdentity(app)}
        }
    }
}
