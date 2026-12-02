package dev.ventry.raschet.sync

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.PublicKey
import java.util.UUID

/** VRT1 framing. Recipients are independently verified, not discovered from the relay. */
internal object SharedBookRotationFrame {
    private val MAGIC="VRT1".toByteArray(Charsets.US_ASCII)
    const val MAX=SharedBookCipher.MAX+100008
    class Plan internal constructor(val binding:SharedBookCipher.Binding,val revoke:UUID?,
        private val frame:ByteArray,private val snapshotOffset:Int){
        fun bytes()=frame.copyOf()
        fun snapshot()=frame.copyOfRange(snapshotOffset,frame.size)
        override fun toString()="SharedBookRotationPlan(redacted)"
    }
    fun prepare(plain:ByteArray,key:ByteArray,binding:SharedBookCipher.Binding,
        owner:UUID,signing:KeyPair,recipients:Map<UUID,PublicKey>,revoke:UUID?):Plan{
        require(owner!=UUID(0,0)&&revoke!=owner&&recipients.size<=63)
        require(recipients.keys.none{it==owner||it==revoke||it==UUID(0,0)})
        val packets=JSONArray()
        for((device,pub) in recipients.entries.sortedBy{it.key.toString()}){
            val context=SharedBookKeyTransfer.Context(binding.book,owner,device,binding.epoch,binding.operation)
            val packet=SharedBookKeyTransfer.seal(key,context,signing,pub)
            packets.put(JSONObject().put("device_id",device.toString())
                .put("packet_hex",SharedBookEnrollmentHttp.hex(packet)))
        }
        val manifest=packets.toString().toByteArray(Charsets.UTF_8)
        require(manifest.size in 1..100000)
        val snapshot=SharedBookCipher.seal(plain,key,binding)
        return decode(MAGIC+ByteBuffer.allocate(4).putInt(manifest.size).array()+manifest+snapshot,revoke)
    }
    /** Parsing checks structure, not authenticity. Persistent callers must verify journal MAC. */
    fun decode(frame:ByteArray,revoke:UUID?):Plan{
        require(frame.size in 90..MAX&&frame.copyOfRange(0,4).contentEquals(MAGIC))
        val size=ByteBuffer.wrap(frame,4,4).int
        require(size in 1..100000&&frame.size-8-size in 81..SharedBookCipher.MAX)
        val offset=8+size
        val entries=JSONArray(frame.copyOfRange(8,offset).toString(Charsets.UTF_8))
        require(entries.length()<=63)
        val ids=HashSet<UUID>()
        for(i in 0 until entries.length()){
            val j=entries.getJSONObject(i)
            require(j.keys().asSequence().toSet()==setOf("device_id","packet_hex"))
            val raw=j.getString("device_id");val id=UUID.fromString(raw)
            require(id!=UUID(0,0)&&id.toString()==raw&&id!=revoke&&ids.add(id))
            val hex=j.getString("packet_hex")
            require(hex.length in 1054..1212&&hex.length%2==0&&hex.all{it in "0123456789abcdef"})
        }
        val binding=SharedBookCipher.inspect(frame.copyOfRange(offset,frame.size))
        return Plan(binding,revoke,frame.copyOf(),offset)
    }
}
