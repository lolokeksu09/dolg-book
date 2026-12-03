package dev.ventry.raschet.sync

import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** Typed client for the isolated v2 team API. No endpoint discovery or production origin. */
internal class SharedBookTeamHttp(private val connect:(String)->HttpsURLConnection) {
    enum class Role(val wire:String,val label:String) {
        OWNER("owner","Владелец"), EDITOR("editor","Редактор"), READER("reader","Наблюдатель");
        companion object { fun parse(s:String)=entries.singleOrNull{it.wire==s} ?: error("Unknown role.") }
    }
    enum class InviteStatus(val wire:String,val label:String) {
        PENDING("pending","Ожидает"), CLAIMED("claimed","Принято"), CANCELED("canceled","Отменено"), EXPIRED("expired","Истекло");
        companion object { fun parse(s:String)=entries.singleOrNull{it.wire==s} ?: error("Unknown invitation status.") }
    }
    data class Self(val device:UUID,val role:Role,val revision:Long,val epoch:Long)
    data class Device(val id:UUID,val role:Role?,val revoked:Boolean,val roleVersion:Long)
    data class Invite(val transfer:UUID,val device:UUID,val role:Role,val epoch:Long,val expires:OffsetDateTime,val status:InviteStatus)
    data class Roster(val revision:Long,val epoch:Long,val devices:List<Device>,val invites:List<Invite>)
    data class Event(val operation:UUID,val actor:UUID,val device:UUID,val before:Role,val after:Role,val changedAt:OffsetDateTime)
    data class Change(val operation:UUID,val device:UUID,val expected:Role,val target:Role,val expectedVersion:Long) {
        init { require(operation!=UUID(0,0)&&device!=UUID(0,0)&&expected!=Role.OWNER&&target!=Role.OWNER&&expected!=target&&expectedVersion>=0) }
    }
    enum class Error { DENIED, CONFLICT, RETRY, INVALID, TLS }
    sealed interface Result<out T> {
        data class Ok<T>(val value:T):Result<T>
        data class Failed(val error:Error):Result<Nothing>
    }
    private fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun fields(j:JSONObject,vararg names:String) { require(j.keys().asSequence().toSet()==names.toSet()) }
    private fun str(j:JSONObject,k:String)=j.get(k) as? String ?: error("Invalid string.")
    private fun uuid(j:JSONObject,k:String):UUID {
        val s=str(j,k)
        return UUID.fromString(s).also{require(it.toString()==s&&it!=UUID(0,0))}
    }
    private fun number(j:JSONObject,k:String):Long=when(val n=j.get(k)){
        is Int->n.toLong();is Long->n;else->error("Invalid number.")
    }.also{require(it>=0)}
    private fun epoch(j:JSONObject,k:String)=number(j,k).also{require(it>0)}
    private fun role(j:JSONObject,k:String)=Role.parse(str(j,k))
    private fun memberRole(j:JSONObject,k:String)=role(j,k).also{require(it!=Role.OWNER)}
    private fun <T> rows(a:JSONArray,limit:Int,parse:(JSONObject)->T):List<T>{
        require(a.length()<=limit)
        return List(a.length()){parse(a.getJSONObject(it))}
    }
    private fun <T> call(book:UUID,token:ByteArray,suffix:String,body:JSONObject?=null,parse:(JSONObject)->T):Result<T>{
        require(book!=UUID(0,0)&&token.size==32)
        val path="/v2/books/$book$suffix"
        var connection:HttpsURLConnection?=null
        try{
            val c=connect(path);connection=c
            require(c.url.protocol=="https"&&c.url.path==path&&c.url.userInfo==null&&c.url.query==null&&c.url.ref==null)
            c.instanceFollowRedirects=false;c.useCaches=false
            c.connectTimeout=8000;c.readTimeout=25000
            c.requestMethod=if(body==null)"GET" else "POST"
            c.setRequestProperty("Authorization","Bearer "+hex(token))
            c.setRequestProperty("Accept-Encoding","identity")
            if(body!=null){
                val bytes=body.toString().toByteArray(Charsets.UTF_8)
                require(bytes.size<=1024)
                c.doOutput=true;c.setFixedLengthStreamingMode(bytes.size)
                c.setRequestProperty("Content-Type","application/json")
                c.outputStream.use{it.write(bytes)}
            }
            return when(c.responseCode){
                200->{
                    require(c.contentType?.substringBefore(';')?.trim()=="application/json")
                    val limit=256*1024
                    val length=c.contentLengthLong
                    require(length in -1L..limit.toLong())
                    val bytes=c.inputStream.use{input->
                        val out=ByteArrayOutputStream()
                        val buffer=ByteArray(4096)
                        while(true){
                            val n=input.read(buffer);if(n<0)break
                            require(n<=limit-out.size());out.write(buffer,0,n)
                        }
                        out.toByteArray()
                    }
                    if(length>=0)require(bytes.size.toLong()==length)
                    val reader=Charsets.UTF_8.newDecoder()
                    val json=JSONObject(reader.decode(java.nio.ByteBuffer.wrap(bytes)).toString())
                    Result.Ok(parse(json))
                }
                401,403,404->Result.Failed(Error.DENIED)
                409->Result.Failed(Error.CONFLICT)
                408,425,429,in 500..599->Result.Failed(Error.RETRY)
                else->Result.Failed(Error.INVALID)
            }
        }catch(_:SSLException){return Result.Failed(Error.TLS)}
        catch(_:java.nio.charset.CharacterCodingException){return Result.Failed(Error.INVALID)}
        catch(_:IOException){return Result.Failed(Error.RETRY)}
        catch(_:IllegalArgumentException){return Result.Failed(Error.INVALID)}
        catch(_:IllegalStateException){return Result.Failed(Error.INVALID)}
        catch(_:org.json.JSONException){return Result.Failed(Error.INVALID)}
        catch(_:java.time.DateTimeException){return Result.Failed(Error.INVALID)}
        finally{connection?.disconnect()}
    }
    fun self(book:UUID,token:ByteArray)=call(book,token,"/self"){j->
        fields(j,"device_id","role","revision","epoch")
        Self(uuid(j,"device_id"),role(j,"role"),number(j,"revision"),epoch(j,"epoch"))
    }
    fun roster(book:UUID,token:ByteArray)=call(book,token,"/team"){j->
        fields(j,"revision","epoch","devices","invites")
        val devices=rows(j.getJSONArray("devices"),64){d->
            fields(d,"device_id","role","revoked","role_version")
            val revoked=d.get("revoked") as? Boolean ?: error("Invalid revoked flag.")
            val r=if(d.isNull("role"))null else role(d,"role")
            require((r==null)==revoked)
            Device(uuid(d,"device_id"),r,revoked,number(d,"role_version"))
        }
        require(devices.map{it.id}.toSet().size==devices.size&&devices.count{it.role==Role.OWNER}==1)
        val invites=rows(j.getJSONArray("invites"),256){i->
            fields(i,"transfer_id","device_id","role","epoch","expires_at","status")
            Invite(uuid(i,"transfer_id"),uuid(i,"device_id"),memberRole(i,"role"),epoch(i,"epoch"),
                OffsetDateTime.parse(str(i,"expires_at")),InviteStatus.parse(str(i,"status")))
        }
        require(invites.map{it.transfer}.toSet().size==invites.size)
        Roster(number(j,"revision"),epoch(j,"epoch"),devices,invites)
    }
    fun audit(book:UUID,token:ByteArray)=call(book,token,"/team/audit"){j->
        fields(j,"events")
        val events=rows(j.getJSONArray("events"),100){e->
            fields(e,"operation_id","actor_id","device_id","before_role","after_role","changed_at")
            val before=memberRole(e,"before_role");val after=memberRole(e,"after_role")
            require(before!=after)
            Event(uuid(e,"operation_id"),uuid(e,"actor_id"),uuid(e,"device_id"),before,after,OffsetDateTime.parse(str(e,"changed_at")))
        }
        require(events.map{it.operation}.toSet().size==events.size)
        events
    }
    private fun ok(j:JSONObject){fields(j,"status");require(str(j,"status")=="ok")}
    fun change(book:UUID,token:ByteArray,value:Change)=call(book,token,"/team/${value.device}/role",
        JSONObject().put("operation_id",value.operation.toString()).put("expected_role",value.expected.wire)
            .put("role",value.target.wire).put("expected_role_version",value.expectedVersion),::ok)
    fun cancel(book:UUID,token:ByteArray,transfer:UUID):Result<Unit>{
        require(transfer!=UUID(0,0))
        return call(book,token,"/invites/$transfer/cancel",JSONObject(),::ok)
    }
}
