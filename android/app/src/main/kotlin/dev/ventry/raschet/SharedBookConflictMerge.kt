package dev.ventry.raschet

import android.database.sqlite.SQLiteDatabase
import dev.ventry.raschet.sync.SharedBookCipher
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader

/**
 * Conservative additive reconciliation. Never picks a winner for differing
 * metadata or competing operations on the same client. All three books must
 * pass the existing financial importer. No network, disk or ledger mutation.
 */
internal object SharedBookConflictMerge {
    enum class Reason { CLIENT_METADATA, FINANCIAL_HISTORY, AUXILIARY_DATA, DUPLICATE_ID, INVALID_BOOK, ANCESTOR_UNPROVEN }
    class Blocked(val reason:Reason):IllegalArgumentException("Conflict requires review: $reason")
    class Merged(val canonical:String,val clients:Int,val operations:Int) {
        override fun toString()="MergedSharedBook(redacted)"
    }
    private fun blocked(reason:Reason):Nothing=throw Blocked(reason)

    fun normalize(source:String):String {
        require(source.toByteArray(Charsets.UTF_8).size<=SharedBookCipher.MAX_PLAIN)
        return SQLiteDatabase.create(null).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("PRAGMA temp_store=MEMORY")
            LedgerSchema.create(db)
            StringReader(source).use { LedgerJson.restore(db,it) }
            SharedBookGuardedApply.canonical(db)
        }
    }

    private fun rows(book:JSONObject,name:String):List<JSONObject> {
        val array=book.optJSONArray(name) ?: return emptyList()
        return List(array.length()){array.getJSONObject(it)}
    }
    private fun same(a:JSONObject,b:JSONObject)=a.toString()==b.toString()
    private fun prefix(a:List<JSONObject>,b:List<JSONObject>)=
        a.size<=b.size && a.indices.all{same(a[it],b[it])}

    /**
     * Reconstruct only rows present identically in all three validated books.
     * Its canonical fingerprint must match the independently acknowledged
     * ancestor. No inference from timestamps, revision numbers or a dirty book.
     * If shared additions, a restore, missing rows or different metadata make
     * reconstruction ambiguous, refuse the merge rather than resurrect data.
     */
    private fun verifyAncestor(books:List<JSONObject>,expected:String){
        require(expected.matches(Regex("[0-9a-f]{64}")))
        fun intersection(field:String):List<JSONObject>{
            val lists=books.map{rows(it,field)}
            val maps=lists.drop(1).map{list->list.associateBy{it.getString("id")}}
            val common=lists.first().filter{row->
                maps.all{other->other[row.getString("id")]?.let{same(row,it)}==true}
            }
            if(field=="entries"){
                val ids=common.map{it.getString("id")}.toHashSet()
                if(lists.any{list->list.filter{it.getString("id") in ids}.map{it.getString("id")}!=common.map{it.getString("id")}})
                    blocked(Reason.ANCESTOR_UNPROVEN)
            }
            return common
        }
        val version=books.maxOf{it.getInt("version")}
        val common=JSONObject().put("version",version)
            .put("clients",JSONArray(intersection("clients")))
            .put("entries",JSONArray(intersection("entries")))
        if(version>=4)common.put("products",JSONArray(rows(books.first(),"products")))
        if(version>=5)common.put("plans",JSONArray(rows(books.first(),"plans")))
        if(version>=6)common.put("directory",JSONArray(rows(books.first(),"directory")))
        val canonical=try{normalize(common.toString())}
            catch(_:IllegalArgumentException){blocked(Reason.ANCESTOR_UNPROVEN)}
        if(SharedBookGuardedApply.fingerprint(canonical)!=expected)
            blocked(Reason.ANCESTOR_UNPROVEN)
    }

    /** Use canonical validated snapshots; remote order first, append missing local
     * rows in their original order. Every per-client financial history must be
     * a prefix of the chosen longest history. Cross-client global order may change. */
    fun merge(remote:String,pending:String,local:String,acknowledgedFingerprint:String):Merged {
        try {
            val books=listOf(remote,pending,local).map{JSONObject(normalize(it))}
            val clients=linkedMapOf<String,JSONObject>()
            val operations=linkedMapOf<String,JSONObject>()
            val longest=linkedMapOf<String,List<JSONObject>>()
            for(book in books) {
                for(row in rows(book,"clients")) {
                    val id=row.getString("id")
                    val previous=clients.putIfAbsent(id,row)
                    if(previous!=null && !same(previous,row)) blocked(Reason.CLIENT_METADATA)
                }
                val entries=rows(book,"entries")
                for(row in entries) {
                    val previous=operations.putIfAbsent(row.getString("id"),row)
                    if(previous!=null && !same(previous,row)) blocked(Reason.DUPLICATE_ID)
                }
                for((id,history) in entries.groupBy{it.getString("clientId")}) {
                    val previous=longest[id]
                    if(previous==null || prefix(previous,history)) longest[id]=history
                    else if(!prefix(history,previous)) blocked(Reason.FINANCIAL_HISTORY)
                }
            }
            // No guessed catalog/plan/directory merge: retain only identical auxiliary data.
            for(field in listOf("products","plans","directory")) {
                val expected=rows(books.first(),field).map{it.toString()}
                if(books.any{rows(it,field).map{r->r.toString()}!=expected}) blocked(Reason.AUXILIARY_DATA)
            }
            val ordered=operations.values.toList()
            // Every selected history must survive the global stable union in exact per-client order.
            for((id,history) in ordered.groupBy{it.getString("clientId")}) {
                if(!prefix(history,checkNotNull(longest[id])) || history.size!=longest[id]!!.size)
                    blocked(Reason.FINANCIAL_HISTORY)
            }
            verifyAncestor(books,acknowledgedFingerprint)
            val version=books.maxOf{it.getInt("version")}
            val result=JSONObject().put("version",version)
                .put("clients",JSONArray(clients.values.toList())).put("entries",JSONArray(ordered))
            if(version>=4)result.put("products",JSONArray(rows(books.first(),"products")))
            if(version>=5)result.put("plans",JSONArray(rows(books.first(),"plans")))
            if(version>=6)result.put("directory",JSONArray(rows(books.first(),"directory")))
            return Merged(normalize(result.toString()),clients.size,operations.size)
        } catch(e:Blocked) { throw e }
        catch(_:IllegalArgumentException) { blocked(Reason.INVALID_BOOK) }
        catch(_:java.io.IOException) { blocked(Reason.INVALID_BOOK) }
        catch(_:org.json.JSONException) { blocked(Reason.INVALID_BOOK) }
        catch(_:android.database.sqlite.SQLiteException) { blocked(Reason.INVALID_BOOK) }
    }
}
