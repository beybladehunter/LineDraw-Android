package com.linedraw.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.linedraw.app.core.ResultRecord
import com.linedraw.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 規格 §10.1：升級不得丟失既有使用者紀錄。
 * 這裡用 0.1.3（資料庫版本 1）匯出的結構檔，在檔案層級重建一份「舊版資料庫」，塞入舊版的使用者紀錄與批次資料，
 * 再用新版 Room（版本 2）加上 MIGRATION_1_2 開啟。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun createV1(file: File) {
        val schema = File("schemas/com.linedraw.app.data.DrawDatabase/1.json").readText()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        val json = com.linedraw.app.core.Json.parseObject(schema)!!
        val database = json["database"] as Map<*, *>
        for (e in database["entities"] as List<*>) {
            val m = e as Map<*, *>
            db.execSQL((m["createSql"] as String).replace("\${TABLE_NAME}", m["tableName"] as String))
        }
        for (q in database["setupQueries"] as List<*>) db.execSQL(q as String)
        db.version = 1
        // 舊版資料：真實清單列、舊測試區列、模擬列、使用者紀錄（各種舊狀態）、批次、批次項目、操作診斷、續跑與撤銷暫存
        db.execSQL("INSERT INTO draws VALUES('real1:aaa','real1','coupon:1654883387-DxN9w07M:01M8Y3957QHWZRYSZVX8N22TY4','台北店','台北市','BX-54','https://lin.ee/x','抽選時間',1,2,0,0,0,10)")
        db.execSQL("INSERT INTO draws VALUES('pilot:01M34QPHTDYX6TQ5F0M5TKP5J7','pilot:1','coupon:app:P','陀螺獵人','實機測試','測試','https://lin.ee/y','期間',1,2,1,0,0,10)")
        db.execSQL("INSERT INTO draws VALUES('demo:friend','demo:friend','demo:friend','測試店','模擬資料','模擬','linedraw-fixture://friend','模擬',1,2,2,0,1,10)")
        for ((i, st) in listOf("SUBMITTED", "COMPLETE", "ALREADY", "MANUAL", "REVIEW").withIndex()) {
            db.execSQL("INSERT INTO records VALUES('我的紀錄','coupon:1654883387-DxN9w07M:KEY$i','BX-5$i','台北店','$st','未提供','舊版證據$i',${1000 + i})")
        }
        db.execSQL("INSERT INTO records VALUES('__five_links__:我的紀錄','coupon:app:P','陀螺獵人抽選測試','陀螺獵人','COMPLETE','未提供','測試區',2000)")
        db.execSQL("INSERT INTO records VALUES('小孩的紀錄','coupon:1654883387-DxN9w07M:KEY0','BX-50','台北店','SUBMITTED','未提供','另一份',3000)")
        db.execSQL("INSERT INTO batches VALUES('b1','我的紀錄','RUNNING',0,1,1,0,'準備開始',1)")
        db.execSQL("INSERT INTO batch_items VALUES('b1',0,'k','p','s','u',1,2,'PENDING','OPEN',0,0,'等待處理',1)")
        db.execSQL("INSERT INTO attempts(batchId,position,action,disposition,at) VALUES('b1',0,'SUBMIT','INTENT',1)")
        db.execSQL("INSERT INTO metadata VALUES('lastSync','12345')")
        db.execSQL("INSERT INTO metadata VALUES('syncSummary','164 筆')")
        db.execSQL("INSERT INTO metadata VALUES('continuation:b1','{}')")
        db.execSQL("INSERT INTO metadata VALUES('manualUndo:abc','{}')")
        db.execSQL("INSERT INTO metadata VALUES('lastFiveLinkSync','999')")
        db.close()
    }

    @Test fun upgradeKeepsEveryUserRecordAndRealCatalogRowsAndDropsOnlyObsoleteData() = runBlocking {
        val file = context.getDatabasePath("linedraw-migration.db").also { it.parentFile!!.mkdirs(); it.delete() }
        createV1(file)
        val db = Room.databaseBuilder(context, DrawDatabase::class.java, "linedraw-migration.db")
            .addMigrations(MIGRATION_1_2).allowMainThreadQueries().build()
        try {
            val dao = db.dao()
            // 1) 使用者紀錄：全部原樣保留（含各種舊狀態、不同本機設定檔、測試區紀錄）
            val sqlite = db.openHelper.readableDatabase
            val all = sqlite.query("SELECT profile, activityKey, status, evidence, updatedAt FROM records ORDER BY updatedAt").use { c ->
                generateSequence { if (c.moveToNext()) listOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4).toString()) else null }.toList()
            }
            assertEquals(7, all.size)
            assertEquals(listOf("SUBMITTED", "COMPLETE", "ALREADY", "MANUAL", "REVIEW"), all.take(5).map { it[2] })
            assertEquals("舊版證據3", all[3][3])
            assertTrue(all.any { it[0] == "__five_links__:我的紀錄" } && all.any { it[0] == "小孩的紀錄" })
            assertEquals("SUBMITTED", dao.record("小孩的紀錄", "coupon:1654883387-DxN9w07M:KEY0")!!.status)
            assertEquals(7, dao.legacyRecords().size)
            // 2) 正式清單列與同步資訊保留
            assertEquals(listOf("real1:aaa"), dao.currentDraws(false).map { it.rowKey })
            assertEquals("12345", dao.meta("lastSync")!!.value); assertEquals("164 筆", dao.meta("syncSummary")!!.value)
            // 3) 只刪除已不存在功能的暫存資料
            assertNull(dao.meta("continuation:b1")); assertNull(dao.meta("manualUndo:abc")); assertNull(dao.meta("lastFiveLinkSync"))
            assertTrue(dao.draws(listOf("pilot:01M34QPHTDYX6TQ5F0M5TKP5J7", "demo:friend")).isEmpty())
            val tables = sqlite.query("SELECT name FROM sqlite_master WHERE type='table'").use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
            assertTrue(tables.none { it in setOf("batches", "batch_items", "attempts") })
            assertTrue(tables.containsAll(listOf("draws", "records", "metadata")))
            // 4) 升級後新紀錄與舊紀錄共存，不互相覆寫
            val store = RoomResultStore(db)
            assertTrue(store.save(ResultRecord("acct:abc", "coupon:1654883387-DxN9w07M:KEY0", "WON", "T1", "", "BX-50", 5000)))
            assertEquals("SUBMITTED", dao.record("我的紀錄", "coupon:1654883387-DxN9w07M:KEY0")!!.status)
            assertEquals(7, dao.legacyRecords().size)
        } finally { db.close() }
    }

    @Test fun resultStoreKeepsDefiniteResultsAndLetsErrorBeRetried() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, DrawDatabase::class.java).allowMainThreadQueries().build()
        try {
            val store = RoomResultStore(db)
            fun rec(s: String, t: Long = 1) = ResultRecord("acct:1", "coupon:a:K", s, "ticket", "m", "標題", t)
            assertNull(store.get("acct:1", "coupon:a:K"))
            assertTrue(store.save(rec("ERROR", 1)))
            assertTrue(store.save(rec("LOST", 2)))
            assertFalse(store.save(rec("WON", 3))); assertFalse(store.save(rec("ERROR", 4)))
            val r = store.get("acct:1", "coupon:a:K")!!
            assertEquals("LOST", r.status); assertEquals(2L, r.updatedAtMs); assertEquals("ticket", r.ticketId)
            assertTrue(store.save(ResultRecord("acct:2", "coupon:a:K", "WON", null, "", "標題", 5)))   // 不同帳號互相隔離
            assertEquals("LOST", store.get("acct:1", "coupon:a:K")!!.status)
        } finally { db.close() }
    }
}
