package com.linedraw.app.data

/** 獨立版僅讀取 Funbox，保留既有活動識別及本機紀錄格式。 */
enum class DrawCatalog(val id: String, val label: String, val url: String) {
    FUNBOX("funbox", "Funbox 原站", SOURCE_URL);

    val dataUrl get() = url
    fun parse(payload: String, now: Long = System.currentTimeMillis()): List<Draw> = DrawParser().parse(payload, now)
    /** 手動新增（manual:）與舊版測試列（pilot:）不屬於 Funbox 清單，同步時不可被封存或覆寫。 */
    fun owns(draw: Draw): Boolean = !draw.demo && !draw.rowKey.startsWith("catalog:") &&
        !draw.rowKey.startsWith("manual:") && !draw.rowKey.startsWith("pilot:")
    fun scope(draw: Draw): Draw = draw
    fun metaKey(key: String): String = key
    val preferenceScope get() = "website"

    companion object {
        fun fromId(id: String?): DrawCatalog {
            require(id == null || id == FUNBOX.id) { "此版本僅支援 Funbox 來源" }
            return FUNBOX
        }
    }
}
