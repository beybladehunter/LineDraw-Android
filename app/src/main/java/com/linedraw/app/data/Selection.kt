package com.linedraw.app.data

/** 活動清單的勾選規則。把「可不可以勾選」寫成純函式，才能用大量資料驗證「全選沒有數量上限」。 */
object Selection {
    /** 沒封存、沒截止、還沒有結果、也沒有進行中的任務。 */
    fun pickable(d: Draw, now: Long, hasResult: Boolean, hasActiveJob: Boolean): Boolean =
        !d.archived && d.eligibility(now).let { it != Eligibility.EXPIRED && it != Eligibility.ARCHIVED } && !hasResult && !hasActiveJob

    /** 「全選」會選到的所有活動（依清單順序）。數量沒有上限：清單裡有幾個可以選的，就選幾個。 */
    fun pickableKeys(rows: List<Draw>, now: Long, hasResult: (Draw) -> Boolean, hasActiveJob: (Draw) -> Boolean): List<String> =
        rows.filter { pickable(it, now, hasResult(it), hasActiveJob(it)) }.map { it.rowKey }
}
