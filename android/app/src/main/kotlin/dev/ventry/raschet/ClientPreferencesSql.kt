package dev.ventry.raschet

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** Client preferences are part of the book, not a second balance or a second ledger. */
internal object ClientPreferencesSql {
    data class Record(val clientId:String,val favorite:Boolean=false,val archived:Boolean=false,val limit:Long=0) {
        fun json()=JSONObject().put("clientId",clientId).put("favorite",favorite)
            .put("archived",archived).put("limit",limit)
        companion object {
            fun parse(j:JSONObject):Record {
                require(j.keys().asSequence().toSet()==setOf("clientId","favorite","archived","limit")) {
                    "Некорректные настройки клиента."
                }
                val id=j.get("clientId")
                val favorite=j.get("favorite")
                val archived=j.get("archived")
                val limit=j.get("limit")
                require(id is String && id.isNotEmpty() && id.length<=100 &&
                    favorite is Boolean && archived is Boolean && (limit is Int || limit is Long)) {
                    "Некорректные настройки клиента."
                }
                val cents=(limit as Number).toLong()
                require(cents in 0..LedgerStore.MAX_AMOUNT) { "Неверный лимит задолженности." }
                require(favorite || archived || cents!=0L) { "Пустые настройки клиента." }
                return Record(id,favorite,archived,cents)
            }
        }
    }

    @JvmStatic fun create(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE client_preferences (client_id TEXT PRIMARY KEY NOT NULL REFERENCES clients(id), favorite INTEGER NOT NULL CHECK(favorite IN (0,1)), archived INTEGER NOT NULL CHECK(archived IN (0,1)), debt_limit INTEGER NOT NULL CHECK(debt_limit>=0 AND debt_limit<=${LedgerStore.MAX_AMOUNT}))")
    }
    @JvmStatic fun rows(db:SQLiteDatabase):List<Record> =
        db.rawQuery("SELECT client_id,favorite,archived,debt_limit FROM client_preferences ORDER BY client_id",null).use { c ->
            buildList { while(c.moveToNext())add(Record(c.getString(0),c.getInt(1)!=0,c.getInt(2)!=0,c.getLong(3))) }
        }
    @JvmStatic fun record(db:SQLiteDatabase,id:String):Record =
        db.rawQuery("SELECT favorite,archived,debt_limit FROM client_preferences WHERE client_id=?",arrayOf(id)).use { c ->
            if(c.moveToFirst())Record(id,c.getInt(0)!=0,c.getInt(1)!=0,c.getLong(2))else Record(id)
        }
    @JvmStatic fun ids(db:SQLiteDatabase,key:String):Set<String> {
        require(key=="favorites" || key=="archived")
        return rows(db).filter{if(key=="favorites")it.favorite else it.archived}.mapTo(HashSet()){it.clientId}
    }
    @JvmStatic fun insert(db:SQLiteDatabase,r:Record) {
        require(r.limit in 0..LedgerStore.MAX_AMOUNT)
        val values=ContentValues().apply {
            put("client_id",r.clientId);put("favorite",if(r.favorite)1 else 0)
            put("archived",if(r.archived)1 else 0);put("debt_limit",r.limit)
        }
        db.insertOrThrow("client_preferences",null,values)
    }
    private fun update(db:SQLiteDatabase,id:String,change:(Record)->Record) {
        db.beginTransaction()
        try {
            require(LedgerSql.hasClient(db,id)) { "Клиент не найден." }
            val next=change(record(db,id))
            db.delete("client_preferences","client_id=?",arrayOf(id))
            if(next.favorite || next.archived || next.limit!=0L)insert(db,next)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @JvmStatic fun setFlag(db:SQLiteDatabase,id:String,key:String,value:Boolean) {
        require(key=="favorites" || key=="archived")
        update(db,id){old->
            if(key=="favorites")old.copy(favorite=value)
            else {
                if(value)require(LedgerStore.balance(LedgerSql.entries(db,id),id)==0L) { "Сначала погасите долг." }
                old.copy(archived=value)
            }
        }
    }
    @JvmStatic fun setLimit(db:SQLiteDatabase,id:String,cents:Long) {
        require(cents in 0..LedgerStore.MAX_AMOUNT) { "Неверный лимит задолженности." }
        update(db,id){it.copy(limit=cents)}
    }
    @JvmStatic fun migrate(db:SQLiteDatabase,legacy:ClientDirectory) {
        for(client in LedgerSql.clients(db)) {
            val r=Record(client.id,legacy.favorite(client.id),legacy.archiveFlag(client.id),legacy.debtLimit(client.id))
            if(r.favorite || r.archived || r.limit!=0L)insert(db,r)
        }
    }
}
