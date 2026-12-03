package dev.ventry.raschet.sync

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * Isolated M-04b wire adapter. There is deliberately no production origin,
 * runtime endpoint override, permissive trust manager or public entry point.
 * The caller must provide an authenticated, fixed-origin TLS connection.
 */
internal class SharedBookHttp(private val openConnection: (String) -> HttpsURLConnection) {
    sealed interface Upload {
        data class Accepted(val receipt: SharedBookOutbox.Receipt) : Upload
        data object Retry : Upload
        data object Conflict : Upload
        data object AccessDenied : Upload
        data object InvalidResponse : Upload
        data object TlsRejected : Upload
    }

    private val alphabet = "0123456789abcdef"
    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val v = byte.toInt() and 255
            append(alphabet[v ushr 4]); append(alphabet[v and 15])
        }
    }
    private fun unhex(text: String): ByteArray {
        require(text.length == 64 && text.all { it in alphabet })
        return ByteArray(32) { i ->
            ((alphabet.indexOf(text[i*2]) shl 4) or alphabet.indexOf(text[i*2+1])).toByte()
        }
    }
    private fun integer(j: JSONObject, key: String): Long = when (val value = j.get(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("Invalid integer receipt.")
    }
    private fun receipt(bytes: ByteArray, pending: SharedBookOutbox.Pending): SharedBookOutbox.Receipt {
        val j = JSONObject(bytes.toString(Charsets.UTF_8))
        require(j.keys().asSequence().toSet() == setOf("operation_id","revision","epoch","digest"))
        val id = j.get("operation_id") as? String ?: error("Invalid operation ID.")
        val operation = UUID.fromString(id)
        require(id == operation.toString())
        val digest = unhex(j.get("digest") as? String ?: error("Invalid receipt digest."))
        val result = SharedBookOutbox.Receipt(operation, integer(j,"epoch"),integer(j,"revision"),digest)
        require(result.operation == pending.binding.operation &&
            result.epoch == pending.binding.epoch &&
            result.revision == pending.binding.acceptedRevision &&
            MessageDigest.isEqual(result.digest,pending.digest))
        return result
    }

    fun upload(pending: SharedBookOutbox.Pending, deviceToken: ByteArray): Upload {
        require(deviceToken.size == 32 && !pending.conflict)
        require(SharedBookCipher.inspect(pending.envelope) == pending.binding)
        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(pending.envelope),pending.digest))
        return transmit(pending,deviceToken,pending.envelope,false,null)
    }

    /** Rotation receipt hashes VSB1 only, not the surrounding VRT1 manifest. */
    fun rotate(plan:SharedBookRotationFrame.Plan,deviceToken:ByteArray):Upload {
        require(deviceToken.size==32)
        val snapshot=plan.snapshot()
        val pending=SharedBookOutbox.Pending(plan.binding,snapshot,
            MessageDigest.getInstance("SHA-256").digest(snapshot),false)
        return transmit(pending,deviceToken,plan.bytes(),true,plan.revoke)
    }

    private fun transmit(pending:SharedBookOutbox.Pending,deviceToken:ByteArray,body:ByteArray,
        rotation:Boolean,revoke:UUID?):Upload {
        val path="/v2/books/${pending.binding.book}/"+(if(rotation)"rotate" else "snapshot")
        var connection: HttpsURLConnection? = null
        try {
            val c=openConnection(path)
            connection=c
            require(c.url.protocol == "https" && c.url.path == path &&
                c.url.userInfo == null && c.url.query == null && c.url.ref == null)
            c.instanceFollowRedirects=false
            c.connectTimeout=8000
            c.readTimeout=25000
            c.useCaches=false
            c.requestMethod="PUT"
            c.doOutput=true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Authorization","Bearer "+hex(deviceToken))
            c.setRequestProperty("Accept-Encoding","identity")
            c.setRequestProperty("Content-Type","application/octet-stream")
            c.setRequestProperty("X-Operation-Id",pending.binding.operation.toString())
            c.setRequestProperty("X-Base-Revision",pending.binding.baseRevision.toString())
            c.setRequestProperty("X-Key-Epoch",pending.binding.epoch.toString())
            if(rotation&&revoke!=null)c.setRequestProperty("X-Revoke-Device",revoke.toString())
            c.outputStream.use { it.write(body) }
            return when (c.responseCode) {
                200 -> {
                    require(c.contentType?.substringBefore(';')?.trim()=="application/json")
                    val length=c.contentLengthLong
                    require(length in -1L..4096L)
                    val bytes=c.inputStream.use { input ->
                        val output=ByteArrayOutputStream()
                        val buf=ByteArray(1024)
                        while(true) {
                            val n=input.read(buf)
                            if(n<0) break
                            require(output.size()+n<=4096)
                            output.write(buf,0,n)
                        }
                        output.toByteArray()
                    }
                    if(length>=0) require(bytes.size.toLong()==length)
                    Upload.Accepted(receipt(bytes,pending))
                }
                409 -> Upload.Conflict
                401,403,404 -> Upload.AccessDenied
                408,425,429,in 500..599 -> Upload.Retry
                else -> Upload.InvalidResponse // redirects and unexpected statuses never follow or acknowledge
            }
        } catch (_: SSLException) {
            return Upload.TlsRejected
        } catch (_: IOException) {
            return Upload.Retry // includes a lost response after a committed PUT
        } catch (_: org.json.JSONException) {
            return Upload.InvalidResponse
        } catch (_: IllegalArgumentException) {
            return Upload.InvalidResponse
        } catch (_: IllegalStateException) {
            return Upload.InvalidResponse
        } finally { connection?.disconnect() }
    }

    sealed interface Download {
        class Snapshot(val revision: Long, val epoch: Long, val envelope: ByteArray) : Download
        data object Retry : Download
        data object AccessDenied : Download
        data object InvalidResponse : Download
        data object TlsRejected : Download
    }

    private fun headerNumber(c: HttpsURLConnection, name: String): Long {
        val text = requireNotNull(c.getHeaderField(name))
        val number = text.toLong()
        require(number >= 0 && text == number.toString())
        return number
    }

    /** Only fetch from the same trusted fixed-origin connection factory as upload. */
    fun download(book: UUID, deviceToken: ByteArray): Download {
        require(book != UUID(0, 0) && deviceToken.size == 32)
        val path = "/v2/books/$book/snapshot"
        var connection: HttpsURLConnection? = null
        try {
            val c = openConnection(path)
            connection = c
            require(c.url.protocol == "https" && c.url.path == path &&
                c.url.userInfo == null && c.url.query == null && c.url.ref == null)
            c.instanceFollowRedirects = false
            c.connectTimeout = 8000
            c.readTimeout = 25000
            c.useCaches = false
            c.requestMethod = "GET"
            c.setRequestProperty("Authorization", "Bearer " + hex(deviceToken))
            c.setRequestProperty("Accept-Encoding", "identity")
            return when (c.responseCode) {
                200 -> {
                    require(c.contentType?.substringBefore(';')?.trim() == "application/octet-stream")
                    val revision = headerNumber(c, "X-Book-Revision")
                    val epoch = headerNumber(c, "X-Key-Epoch")
                    require(epoch > 0)
                    val limit = if (revision == 0L) 0 else SharedBookCipher.MAX
                    val length = c.contentLengthLong
                    require(length in -1L..limit.toLong())
                    val bytes = c.inputStream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            require(n <= limit - out.size()) { "Snapshot exceeds limit." }
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                    if (length >= 0) require(bytes.size.toLong() == length)
                    if (revision == 0L) require(bytes.isEmpty())
                    else {
                        val binding = SharedBookCipher.inspect(bytes)
                        require(binding.book == book && binding.epoch == epoch &&
                            binding.acceptedRevision == revision)
                    }
                    Download.Snapshot(revision, epoch, bytes)
                }
                401,403,404 -> Download.AccessDenied
                408,425,429,in 500..599 -> Download.Retry
                else -> Download.InvalidResponse
            }
        } catch (_: SSLException) {
            return Download.TlsRejected
        } catch (_: IOException) {
            return Download.Retry
        } catch (_: IllegalArgumentException) {
            return Download.InvalidResponse
        } catch (_: IllegalStateException) {
            return Download.InvalidResponse
        } finally { connection?.disconnect() }
    }

    class KeyPacket(val epoch:Long,val operation:UUID,val packet:ByteArray) {
        override fun toString()="RotationKeyPacket(redacted)"
    }
    fun rotationKey(book:UUID,deviceToken:ByteArray):SharedBookTeamHttp.Result<KeyPacket> {
        require(book!=UUID(0,0)&&deviceToken.size==32)
        val path="/v2/books/$book/key"
        var connection:HttpsURLConnection?=null
        try{
            val c=openConnection(path);connection=c
            require(c.url.protocol=="https"&&c.url.path==path&&c.url.userInfo==null&&c.url.query==null&&c.url.ref==null)
            c.requestMethod="GET";c.instanceFollowRedirects=false;c.useCaches=false
            c.connectTimeout=8000;c.readTimeout=25000
            c.setRequestProperty("Authorization","Bearer "+hex(deviceToken))
            c.setRequestProperty("Accept-Encoding","identity")
            return when(c.responseCode){
                200->{
                    require(c.contentType?.substringBefore(';')?.trim()=="application/octet-stream")
                    val epoch=headerNumber(c,"X-Key-Epoch");require(epoch>0)
                    val raw=requireNotNull(c.getHeaderField("X-Transfer-Id"))
                    val operation=UUID.fromString(raw)
                    require(operation!=UUID(0,0)&&operation.toString()==raw)
                    val length=c.contentLengthLong
                    require(length==-1L||length in 527L..606L)
                    val bytes=c.inputStream.use{input->
                        val out=ByteArrayOutputStream();val buffer=ByteArray(607)
                        while(true){val n=input.read(buffer);if(n<0)break;require(n<=606-out.size());out.write(buffer,0,n)}
                        out.toByteArray()
                    }
                    require(bytes.size in 527..606&&(length<0||length==bytes.size.toLong()))
                    SharedBookTeamHttp.Result.Ok(KeyPacket(epoch,operation,bytes))
                }
                401,403,404->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.DENIED)
                408,425,429,in 500..599->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY)
                else->SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)
            }
        }catch(_:SSLException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.TLS)}
        catch(_:IOException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.RETRY)}
        catch(_:IllegalArgumentException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)}
        catch(_:IllegalStateException){return SharedBookTeamHttp.Result.Failed(SharedBookTeamHttp.Error.INVALID)}
        finally{connection?.disconnect()}
    }
}
