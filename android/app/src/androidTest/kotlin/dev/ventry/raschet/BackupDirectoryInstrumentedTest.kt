package dev.ventry.raschet

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupDirectoryInstrumentedTest {
    @Test fun v6RestoresClientSettingsAtomicallyAndLegacyClearsThem(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val source="backup-v6-source-qa.db"
        val target="backup-v6-target-qa.db"
        context.deleteDatabase(source);context.deleteDatabase(target)
        try {
            LedgerStore(context,source).use { book ->
                book.addClient("Synthetic debtor","")
                book.addClient("Synthetic archive","")
                val debtor=book.clients().first{it.name=="Synthetic debtor"}.id
                val paid=book.clients().first{it.name=="Synthetic archive"}.id
                book.addEntry(debtor,"debt",35000L,"","")
                book.addEntry(debtor,"payment",10000L,"","")
                val legacy=book.exportJson()
                val directory=ClientDirectory(book)
                directory.favorite(debtor,true)
                directory.setDebtLimit(debtor,40000L)
                directory.archive(paid,0L,true)
                val backup=book.exportJson()
                assertEquals(6,JSONObject(backup).getInt("version"))
                val plain=dev.ventry.raschet.cloud.CloudBookService.snapshot(book)
                try{assertEquals(backup,plain.toString(Charsets.UTF_8))}finally{plain.fill(0)}
                val points=java.io.File(context.cacheDir,"backup-directory-v6-points")
                points.deleteRecursively()
                try{
                    val vault=RecoveryVault(points)
                    vault.create(book)
                    assertEquals(backup,vault.readLatest())
                }finally{points.deleteRecursively()}
                LedgerStore(context,target).use { restored ->
                    restored.addClient("Original","")
                    restored.importJson(backup)
                    val preferences=ClientDirectory(restored)
                    assertTrue(preferences.favorite(debtor))
                    assertTrue(preferences.archived(paid,0L))
                    assertFalse(preferences.archived(paid,1L))
                    assertEquals(40000L,preferences.debtLimit(debtor))
                    assertEquals(25000L,LedgerStore.balance(restored.entries(),debtor))
                    assertEquals(backup,restored.exportJson())
                    val invalids=listOf(
                        JSONObject(backup).apply{getJSONArray("directory").getJSONObject(0).put("clientId","unknown")},
                        JSONObject(backup).apply{getJSONArray("directory").getJSONObject(0).put("limit",-1)},
                        JSONObject(backup).apply{val rows=getJSONArray("directory");rows.put(rows.getJSONObject(0))},
                        JSONObject(backup).apply{getJSONArray("directory").getJSONObject(0).put("favorite","true")},
                        JSONObject(backup).apply{remove("directory")}
                    )
                    for(bad in invalids){
                        try{restored.importJson(bad.toString());fail("Invalid directory accepted")}
                        catch(_:IllegalArgumentException){}
                        assertEquals(backup,restored.exportJson())
                    }
                    restored.importJson(legacy)
                    assertEquals(legacy,restored.exportJson())
                    assertFalse(preferences.favorite(debtor))
                    assertFalse(preferences.archived(paid,0L))
                    assertEquals(0L,preferences.debtLimit(debtor))
                    restored.importJson(backup)
                }
                LedgerStore(context,target).use { reopened ->
                    assertEquals(backup,reopened.exportJson())
                    assertTrue(ClientDirectory(reopened).favorite(debtor))
                }
            }
        }finally{context.deleteDatabase(source);context.deleteDatabase(target)}
    }
}
