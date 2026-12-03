package dev.ventry.raschet.sync

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** Fixed-origin CI protocol only. No fallback to old membership-creating claim. */
internal class SharedBookEnrollmentHttp(private val connect:(String)->HttpsURLConnection) {
    class Offer(val packet:ByteArray,val challenge:ByteArray) {
        override fun toString()="EnrollmentOffer(redacted)"
    }
    companion object {
        internal fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
        internal fun digest(token:ByteArray):String {
            require(token.size==32)
            return hex(MessageDigest.getInstance("SHA-256").digest(hex(token).toByteArray(Charsets.US_ASCII)))
        }
        private fun decode(s:String,min:Int,max:Int):ByteArray {
            require(s.length%2==0 && s.length/2 in min..max && s.all{it in "0123456789abcdef"})
            return ByteArray(s.length/2){s.substring(it*2,it*2+2).toInt(16).toByte()}
        }
    }
    private fun <T> post(context:SharedBookKeyTransfer.Context,token:ByteArray,suffix:String,
        body:ByteArray,invite:ByteArray?=null,proof:ByteArray?=null,
        parse:(HttpsURLConnection,ByteArray)->T):SharedBookTeamHttp.Result<T> {
        require(token.size==32&&body.size<=4096)
        var connection:HttpsURLConnection?=null
        try{
            val path="/v2/books/${context.book}$suffix"
            val c=connect(path);connection=c
            require(c.url.protocol=="https"&&c.url.path==path&&c.url.userInfo==null&&c.url.query==null&&c.url.ref==null)
            c.requestMethod="POST";c.instanceFollowRedirects=false;c.useCaches=false
            c.connectTimeout=8000;c.readTimeout=25000;c.doOutput=true
            c.setRequestProperty("Authorization","Bearer "+hex(token))
            c.setRequestProperty("Accept-Encoding","identity")
            c.setRequestProperty("Content-Type","application/json")
            invite?.let{require(it.size==32);c.setRequestProperty("X-Invite-Token",hex(it))}
            proof?.let{require(it.size==32);c.setRequestProperty("X-Enrollment-Proof",hex(it))}
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use{it.write(body)}
            return when(c.responseCode){
                200->{
                    val length=c.contentLengthLong
                    require(length in -1L..4096L)
                    val bytes=c.inputStream.use{input->
                        val out=ByteArrayOutputStream();val buffer=ByteArray(1024)
                        while(true){val n=input.read(buffer);if(n<0)break;require(n<=4096-out.size());out.write(buffer,0,n)}
                        out.toByteArray()
                    }
                    if(length>=0)require(bytes.size.toLong()==length)
                    SharedBookTeamHttp.Result.Ok(parse(c,bytes))
                }
                401,403,404->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.DENIED)
                409->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.CONFLICT)
                408,425,429,in 500..599->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY)
                else->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)
            }
        }catch(_:SSLException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.TLS)}
        catch(_:IOException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY)}
        catch(_:IllegalArgumentException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)}
        catch(_:IllegalStateException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)}
        catch(_:org.json.JSONException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)}
        finally{connection?.disconnect()}
    }
    fun issue(context:SharedBookKeyTransfer.Context,ownerToken:ByteArray,role:SharedBookTeamHttp.Role,
        inviteDigest:String,deviceDigest:String,proofDigest:String,offer:Offer):SharedBookTeamHttp.Result<Unit>{
        require(role!=SharedBookTeamHttp.Role.OWNER)
        listOf(inviteDigest,deviceDigest,proofDigest).forEach{decode(it,32,32)}
        val body=JSONObject().put("transfer_id",context.transfer.toString()).put("device_id",context.recipient.toString())
            .put("epoch",context.epoch).put("role",role.wire).put("invite_digest",inviteDigest)
            .put("device_digest",deviceDigest).put("proof_digest",proofDigest)
            .put("packet_hex",hex(offer.packet)).put("challenge_hex",hex(offer.challenge))
        return post(context,ownerToken,"/invites",body.toString().toByteArray()){c,bytes->
            require(c.contentType?.substringBefore(';')?.trim()=="application/json")
            val j=JSONObject(bytes.toString(Charsets.UTF_8));require(j.length()==1&&j.getString("status")=="ok")
        }
    }
    fun fetch(context:SharedBookKeyTransfer.Context,token:ByteArray,invite:ByteArray)=
        post(context,token,"/claim",byteArrayOf(),invite){c,bytes->
            require(c.contentType?.substringBefore(';')?.trim()=="application/json")
            val j=JSONObject(bytes.toString(Charsets.UTF_8))
            require(j.keys().asSequence().toSet()==setOf("epoch","transfer_id","packet_hex","challenge_hex"))
            val epoch=when(val e=j.get("epoch")){is Int->e.toLong();is Long->e;else->error("Invalid epoch.")}
            require(epoch==context.epoch&&j.getString("transfer_id")==context.transfer.toString())
            Offer(decode(j.getString("packet_hex"),527,606),decode(j.getString("challenge_hex"),387,466))
        }
    fun confirm(context:SharedBookKeyTransfer.Context,token:ByteArray,invite:ByteArray,proof:ByteArray,expectedPacket:ByteArray)=
        post(context,token,"/confirm",byteArrayOf(),invite,proof){c,bytes->
            require(c.contentType?.substringBefore(';')?.trim()=="application/octet-stream"&&
                c.getHeaderField("X-Key-Epoch")==context.epoch.toString()&&
                c.getHeaderField("X-Transfer-Id")==context.transfer.toString()&&
                MessageDigest.isEqual(bytes,expectedPacket))
        }
}
