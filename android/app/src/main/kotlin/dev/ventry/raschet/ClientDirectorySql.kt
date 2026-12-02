package dev.ventry.raschet

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** Portable client metadata; one owner, one transaction with the financial ledger. */
internal object ClientDirectorySql {
    data class Record(val clientId:String,val favorite:Boolean=false,val archived:Boolean=false,val debtLimit:Long=0) {
        fun json()=JSONObject().put("clientId",clientId).put("favorite",favorite)
            .put("archived",archived).put("debtLimit",debtLimit)
        fun isEmpty()=!favorite && !archived && debtLimit==0L
    }

    fun create(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE client_directory (client_id TEXT PRIMARY KEY NOT NULL REFERENCES clients(id) ON DELETE CASCADE, favorite INTEGER NOT NULL CHECK(favorite IN (0,1)), archived INTEGER NOT NULL CHECK(archived IN (0,1)), debt_limit INTEGER NOT NULL CHECK(debt_limit BETWEEN 0 AND ${LedgerStore.MAX_AMOUNT}))")
    }

    fun migrate(db:SQLiteDatabase,legacy:ClientDirectory) {
        // Old preferences stay intact; SQLiteOpenHelper commits this migration once.
        // Ignore orphan settings that never belonged to an existing client.
        for(client in LedgerSql.clients(db)) {
            put(db,Record(client.id,legacy.favorite(client.id),legacy.archived(client.id,0L),legacy.debtLimit(client.id)))
        }
    }

    @JvmStatic fun readMap(db:SQLiteDatabase):Map<String,Record> {
        val result=LinkedHashMap<String,Record>()
        db.rawQuery("SELECT client_id,favorite,archived,debt_limit FROM client_directory ORDER BY client_id",null).use { c ->
            while(c.moveToNext()) {
                val row=Record(c.getString(0),c.getInt(1)!=0,c.getInt(2)!=0,c.getLong(3))
                result[row.clientId]=row
            }
        }
        return result
    }

    fun get(db:SQLiteDatabase,id:String):Record =
        db.rawQuery("SELECT favorite,archived,debt_limit FROM client_directory WHERE client_id=?",arrayOf(id)).use { c ->
            if(c.moveToFirst())Record(id,c.getInt(0)!=0,c.getInt(1)!=0,c.getLong(2)) else Record(id)
        }

    private fun validate(record:Record) {
        require(record.clientId.isNotEmpty() && record.clientId.length<=100 &&
            record.debtLimit in 0..LedgerStore.MAX_AMOUNT) { "Некорректные настройки клиента." }
    }

    fun parse(row:JSONObject):Record {
        require(row.keys().asSequence().toSet()==setOf("clientId","favorite","archived","debtLimit")) {
            "Некорректные поля настроек клиента."
        }
        val raw=row.get("debtLimit")
        require(raw is Int || raw is Long) { "Лимит должен быть целым числом копеек." }
        val record=Record(row.get("clientId") as? String ?: throw IllegalArgumentException("Некорректный ID клиента."),
            row.get("favorite") as? Boolean ?: throw IllegalArgumentException("Некорректное избранное."),
            row.get("archived") as? Boolean ?: throw IllegalArgumentException("Некорректный архив."),
            (raw as Number).toLong())
        validate(record)
        return record
    }

    /** Caller owns a SQLite transaction. Empty records are represented by absence. */
    fun put(db:SQLiteDatabase,record:Record) {
        validate(record)
        if(record.isEmpty()) {
            db.delete("client_directory","client_id=?",arrayOf(record.clientId))
        }else{
            val row=ContentValues().apply {
                put("client_id",record.clientId);put("favorite",if(record.favorite)1 else 0)
                put("archived",if(record.archived)1 else 0);put("debt_limit",record.debtLimit)
            }
            check(db.insertWithOnConflict("client_directory",null,row,SQLiteDatabase.CONFLICT_REPLACE)!=-1L) {
                "Не удалось сохранить настройки клиента."
            }
        }
    }

    private fun update(db:SQLiteDatabase,id:String,transform:(Record)->Record) {
        db.beginTransaction()
        try {
            require(LedgerSql.hasClient(db,id)) { "Клиент больше не найден." }
            put(db,transform(get(db,id)))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }

    @JvmStatic fun setFavorite(db:SQLiteDatabase,id:String,value:Boolean)=
        update(db,id){it.copy(favorite=value)}

    @JvmStatic fun setArchived(db:SQLiteDatabase,id:String,value:Boolean)=
        update(db,id){
            // Recheck actual balance at commit, not a possibly stale UI value.
            require(!value || LedgerStore.balance(LedgerSql.entries(db,id),id)==0L) { "Сначала погасите долг." }
            it.copy(archived=value)
        }

    @JvmStatic fun setDebtLimit(db:SQLiteDatabase,id:String,value:Long)=
        update(db,id){it.copy(debtLimit=value)}
}
