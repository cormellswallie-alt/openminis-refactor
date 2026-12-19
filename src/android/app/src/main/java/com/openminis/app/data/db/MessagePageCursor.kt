package com.openminis.app.data.db

/**
 * Sequential scans use the existing (session_id, sort_order) index. OFFSET is
 * local to the last sort_order group, so restored rows sharing both sort_order
 * and created_at preserve SQLite's original ordering, including page splits.
 * Random access continues to use the public offset-based DAO method.
 */
internal class MessagePageCursor(private val sessionId: String) {
    private var floor: Int? = null
    private var consumedAtFloor = 0

    suspend fun next(dao: ChatDao, limit: Int): List<MessageEntity> {
        val last = floor
        val page = if (last == null) dao.loadMessagesPage(sessionId, 0, limit)
        else dao.loadMessagesFromOrder(sessionId, last, consumedAtFloor, limit)
        if (page.isNotEmpty()) {
            val end = page.last().sortOrder
            var first = page.lastIndex
            while (first > 0 && page[first - 1].sortOrder == end) first--
            consumedAtFloor = (if (last == end) consumedAtFloor else 0) + page.size - first
            floor = end
        }
        return page
    }
}
