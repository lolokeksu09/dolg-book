package dev.ventry.raschet.sync

import android.database.sqlite.SQLiteDatabase
import dev.ventry.raschet.BackupSize
import dev.ventry.raschet.LedgerJson
import dev.ventry.raschet.LedgerSchema
import dev.ventry.raschet.LedgerSql
import dev.ventry.raschet.LedgerStore
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Validate using the actual financial importer in an ephemeral SQLite database.
 * Nothing in this class imports into the user's database or advances sync state.
 * A preview is not a merge decision or an authorization to replace local data.
 */
internal class SharedBookFinancialReview(
    private val outbox: SharedBookOutbox,
    private val vault: SharedBookSecretVault
) {
    enum class History { IDENTICAL, APPEND_ONLY, DIVERGENT }
    sealed interface Result {
        data object StateChanged : Result
        data object KeyUnavailable : Result
        data object InvalidSnapshot : Result
        class Preview(
            val revision: Long,
            val localClients: Int, val remoteClients: Int,
            val localOperations: Int, val remoteOperations: Int,
            val history: History,
            val portableContentChanged: Boolean,
            localFingerprint: ByteArray,
            remoteFingerprint: ByteArray
        ) : Result {
            private val localDigest=localFingerprint.copyOf()
            private val remoteDigest=remoteFingerprint.copyOf()
            fun localFingerprint(): ByteArray=localDigest.copyOf()
            fun remoteFingerprint(): ByteArray=remoteDigest.copyOf()
        }
    }

    private data class EntryValue(
        val id:String,val client:String,val kind:String,val amount:Long,
        val date:String,val due:String,val note:String,val reverses:String,val purchase:String?
    )
    private fun value(e:LedgerStore.Entry)=EntryValue(e.id,e.clientId,e.type,e.amount,e.date,e.due,e.note,e.reverses,e.purchase?.encode())

    private fun fingerprint(write: (java.io.Writer)->Unit): ByteArray {
        val digest=MessageDigest.getInstance("SHA-256")
        val sink=object:OutputStream(){override fun write(b:Int){};override fun write(b:ByteArray,off:Int,len:Int){}}
        val writer=OutputStreamWriter(DigestOutputStream(sink,digest),Charsets.UTF_8).buffered()
        write(writer)
        writer.flush()
        return digest.digest()
    }

    /** Run on IO, with the actual ledger supplied by its existing owner. */
    fun review(id:SharedBookOutbox.Identity, candidate:SharedBookPull.Result.Candidate, ledger:LedgerStore):Result {
        val binding=candidate.binding
        if(binding.book!=id.book || binding.epoch!=candidate.local.epoch ||
            binding.acceptedRevision<=candidate.local.revision ||
            outbox.state(id)!=candidate.local || outbox.pending(id)!=null) return Result.StateChanged
        val identity=SharedBookSecretVault.Identity(id.book,id.device,binding.epoch)
        val secret=try{vault.read(identity)}catch(_:Exception){null} ?: return Result.KeyUnavailable
        val plain=secret.use {
            try {SharedBookCipher.open(candidate.encryptedCopy(),it.bookKey,binding)}
            catch(_:java.security.GeneralSecurityException){return Result.InvalidSnapshot}
            catch(_:IllegalArgumentException){return Result.InvalidSnapshot}
        }
        try {
            // SQLite contains plaintext only in this transient connection, never an exported temporary file.
            SQLiteDatabase.create(null).use { scratch ->
                scratch.setForeignKeyConstraintsEnabled(true)
                LedgerSchema.create(scratch)
                try {
                    BackupSize.openUtf8(plain.inputStream()).use { LedgerJson.restore(scratch,it) }
                } catch(_:IllegalArgumentException){return Result.InvalidSnapshot}
                  catch(_:org.json.JSONException){return Result.InvalidSnapshot}
                  catch(_:java.io.IOException){return Result.InvalidSnapshot}
                  catch(_:android.database.sqlite.SQLiteConstraintException){return Result.InvalidSnapshot}
                val remoteClients=LedgerSql.clients(scratch).size
                val remoteEntries=LedgerSql.entries(scratch,null).map(::value)
                val remoteDigest=fingerprint{LedgerJson.write(scratch,it)}
                // Capture a consistent local read using the existing SQLite transaction boundary.
                // This is a preview only; a future apply must recheck against the real ledger transaction.
                val local=ledger.readSnapshot()
                val localEntries=local.entries.map(::value)
                val localDigest=fingerprint{ledger.writeJson(it)}
                val history=when {
                    localEntries==remoteEntries -> History.IDENTICAL
                    remoteEntries.size>=localEntries.size &&
                        remoteEntries.subList(0,localEntries.size)==localEntries -> History.APPEND_ONLY
                    else -> History.DIVERGENT
                }
                if(outbox.state(id)!=candidate.local || outbox.pending(id)!=null) return Result.StateChanged
                return Result.Preview(binding.acceptedRevision,local.clients.size,remoteClients,
                    localEntries.size,remoteEntries.size,history,
                    !MessageDigest.isEqual(localDigest,remoteDigest),localDigest,remoteDigest)
            }
        } finally {plain.fill(0)}
    }
}
