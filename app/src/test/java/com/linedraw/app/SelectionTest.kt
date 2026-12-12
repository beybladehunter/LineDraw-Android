package com.linedraw.app

import com.linedraw.app.data.*
import org.junit.Assert.*
import org.junit.Test

/** 「全選」沒有數量上限：清單裡有幾個可以選的，就選幾個。 */
class SelectionTest {
    private val now = 1_800_000_000_000L
    private fun draw(i: Int, start: Long? = null, end: Long? = null, archived: Boolean = false) = Draw(
        rowKey = "row$i", sourceId = "s$i", activityKey = "coupon:app:KEY%022d".format(i), store = "店${i % 7}", city = "市", product = "商品$i",
        url = "https://lin.ee/x$i", timeLabel = "", startsAt = start, endsAt = end, ordinal = i, archived = archived)

    @Test fun selectAllPicksEveryPickableDrawWithNoCap() {
        val rows = (1..500).map { draw(it) }                         // 500 個時間未確認（可抽）
        val keys = Selection.pickableKeys(rows, now, { false }, { false })
        assertEquals(500, keys.size)
        assertEquals(rows.map { it.rowKey }, keys)
    }

    @Test fun onlyTheReallyUnselectableOnesAreLeftOut() {
        val rows = listOf(
            draw(1), draw(2, start = now - 1000, end = now + 1000), draw(3, start = now + 1000, end = now + 9000),   // 可抽、可抽、尚未開始
            draw(4, start = now - 9000, end = now - 1000),                                                           // 已截止
            draw(5, archived = true),                                                                                // 已封存
            draw(6), draw(7)                                                                                         // 6 已有結果、7 有進行中的任務
        )
        val keys = Selection.pickableKeys(rows, now, hasResult = { it.rowKey == "row6" }, hasActiveJob = { it.rowKey == "row7" })
        assertEquals(listOf("row1", "row2", "row3"), keys)
    }

    @Test fun bigMixedListReportsTheRightCounts() {
        // 148 筆：128 筆已截止、20 筆時間未確認（真實 Funbox 頁面 2026-12-12 的分佈）加上 10 筆測試活動 = 30 筆可以選
        val rows = (1..128).map { draw(it, start = now - 9000, end = now - 1000) } +
            (129..148).map { draw(it) } + (149..158).map { draw(it) }
        val keys = Selection.pickableKeys(rows, now, { false }, { false })
        assertEquals(30, keys.size)
        assertEquals("128 筆已截止的不能選", 128, rows.size - keys.size)
    }
}
