package com.linedraw.app.data

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface DrawDao {
    @Query("SELECT * FROM draws ORDER BY ordinal") fun watchDraws(): Flow<List<Draw>>
    @Query("SELECT * FROM records ORDER BY updatedAt DESC") fun watchRecords(): Flow<List<Record>>
    @Query("SELECT * FROM metadata") fun watchMetadata(): Flow<List<Metadata>>
    @Query("SELECT * FROM metadata WHERE `key` = :key") suspend fun meta(key: String): Metadata?
    @Upsert suspend fun meta(value: Metadata)
    @Query("DELETE FROM metadata WHERE `key` = :key") suspend fun deleteMeta(key: String)
    @Query("SELECT * FROM draws WHERE rowKey IN (:keys) ORDER BY ordinal") suspend fun draws(keys: List<String>): List<Draw>
    @Query("SELECT * FROM draws WHERE demo = :demo AND archived = 0 ORDER BY ordinal") suspend fun currentDraws(demo: Boolean): List<Draw>
    @Query("UPDATE draws SET archived = 1 WHERE rowKey IN (:keys)") suspend fun archiveRows(keys: List<String>)
    @Upsert suspend fun upsertDraws(draws: List<Draw>)
    @Query("DELETE FROM draws WHERE rowKey = :rowKey") suspend fun deleteDraw(rowKey: String)
    @Query("SELECT COUNT(*) FROM draws WHERE rowKey LIKE 'manual:%'") suspend fun manualCount(): Int
    @Query("SELECT * FROM draws WHERE rowKey LIKE 'manual:%' ORDER BY ordinal") suspend fun manualDraws(): List<Draw>
    @Query("UPDATE draws SET activityKey = :canonical WHERE url = :url") suspend fun resolveUrl(url: String, canonical: String)
    @Query("SELECT * FROM records WHERE profile = :profile AND activityKey = :key") suspend fun record(profile: String, key: String): Record?
    @Upsert suspend fun saveRecord(record: Record)
    @Query("SELECT * FROM records WHERE profile NOT LIKE 'acct:%' ORDER BY updatedAt DESC") suspend fun legacyRecords(): List<Record>
}

/**
 * 1 → 2（0.1.x 無障礙版 → 1.0 API 版）。
 * 只刪除「已經不存在的功能」的暫存資料：批次、批次項目、操作診斷、舊測試區的清單列與續跑／撤銷暫存。
 * **records（使用者的抽選紀錄）與 metadata 的其餘內容、draws 的正式清單列完全不動。**
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `batch_items`")
        db.execSQL("DROP TABLE IF EXISTS `batches`")
        db.execSQL("DROP TABLE IF EXISTS `attempts`")
        db.execSQL("DELETE FROM `draws` WHERE `rowKey` LIKE 'pilot:%' OR `demo` = 1")
        db.execSQL("DELETE FROM `metadata` WHERE `key` LIKE 'continuation:%' OR `key` LIKE 'manualUndo:%' OR `key` = 'lastFiveLinkSync'")
    }
}

@Database(entities = [Draw::class, Record::class, Metadata::class], version = 2, exportSchema = true)
abstract class DrawDatabase : RoomDatabase() { abstract fun dao(): DrawDao }
