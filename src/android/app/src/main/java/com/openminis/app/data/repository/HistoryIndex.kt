package com.openminis.app.data.repository

import androidx.room.withTransaction
import com.openminis.app.core.MinisCore
import com.openminis.app.data.db.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** FTS is a candidate generator only. Every result must still pass the original SQL.
 * Stable keys survive VACUUM and message REPLACE. Dirty rows are included immediately,
 * including rows written after candidate SQL is prepared but before the SELECT runs. */
internal object HistorySql {
    val setup = listOf(
        "CREATE VIRTUAL TABLE IF NOT EXISTS om_grams12 USING fts4(tokens, tokenize=simple)",
        "CREATE TABLE IF NOT EXISTS om_docs12(k INTEGER PRIMARY KEY, mid TEXT UNIQUE NOT NULL, dirty INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS om_pending12 ON om_docs12(dirty,k)",
        """CREATE TRIGGER IF NOT EXISTS om_add12 AFTER INSERT ON messages BEGIN
            UPDATE om_docs12 SET dirty=1 WHERE mid=new.id;
            INSERT INTO om_docs12(mid,dirty) SELECT new.id,1 WHERE NOT EXISTS (SELECT 1 FROM om_docs12 WHERE mid=new.id);
        END""",
        """CREATE TRIGGER IF NOT EXISTS om_change12 AFTER UPDATE OF parts_json,id ON messages BEGIN
            UPDATE om_docs12 SET dirty=1 WHERE mid IN (old.id,new.id);
            INSERT INTO om_docs12(mid,dirty) SELECT new.id,1 WHERE NOT EXISTS (SELECT 1 FROM om_docs12 WHERE mid=new.id);
        END""",
        """CREATE TRIGGER IF NOT EXISTS om_delete12 AFTER DELETE ON messages BEGIN
            DELETE FROM om_grams12 WHERE docid=(SELECT k FROM om_docs12 WHERE mid=old.id);
            DELETE FROM om_docs12 WHERE mid=old.id;
        END""",
        "INSERT OR IGNORE INTO om_docs12(mid,dirty) SELECT id,1 FROM messages",
    )
    const val PENDING = """SELECT d.k, CASE WHEN length(CAST(m.parts_json AS BLOB)) <= 16384
        THEN m.parts_json ELSE NULL END FROM om_docs12 d LEFT JOIN messages m ON m.id=d.mid
        WHERE d.dirty=1 ORDER BY d.k LIMIT 32"""
    const val STORE = "INSERT OR REPLACE INTO om_grams12(docid,tokens) VALUES(?,?)"
    const val DONE = "UPDATE om_docs12 SET dirty=0 WHERE k=?"

    fun grams(value: String?): String = value?.let { MinisCore.grams(it.toByteArray(), false)?.decodeToString() } ?: "z"
    fun clause(keyword: String): String? {
        if (!MinisCore.available || keyword.length !in 1..1024 || keyword.toByteArray().decodeToString() != keyword) return null
        val terms = MinisCore.grams(keyword.toByteArray(), true)?.decodeToString() ?: return null
        if (terms.isEmpty() || terms.any { it !in 'a'..'f' && it !in '0'..'9' && it != ' ' }) return null
        // Separate MATCH operations work with both the classic and enhanced FTS4 syntax.
        return """m.id IN (SELECT mid FROM om_docs12 WHERE k IN (
            SELECT docid FROM om_grams12 WHERE tokens MATCH '$terms'
            UNION ALL SELECT docid FROM om_grams12 WHERE tokens MATCH 'z')
            UNION ALL SELECT mid FROM om_docs12 WHERE dirty=1)"""
    }
}

/** Starts only after a qualifying search. Never hold a write transaction across batches. */
internal class HistoryIndex(private val database: AppDatabase) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()
    @Volatile private var ready = false
    @Volatile private var disabled = false

    fun filter(query: String): String? {
        if (disabled) return null
        val where = HistorySql.clause(query) ?: return null
        if (busy.compareAndSet(false, true)) scope.launch {
            try {
                if (!ready) {
                    database.withTransaction {
                        val db = database.openHelper.writableDatabase
                        HistorySql.setup.forEach { db.execSQL(it) }
                    }
                    ready = true
                }
                while (indexBatch()) delay(12)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                disabled = true
            } finally { busy.set(false) }
        }
        return if (ready) where else null
    }

    private suspend fun indexBatch(): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        val batch = ArrayList<Pair<Long, String?>>(32)
        db.query(HistorySql.PENDING).use { rows ->
            while (rows.moveToNext()) batch.add(rows.getLong(0) to rows.getString(1))
        }
        for ((id, value) in batch) {
            currentCoroutineContext().ensureActive()
            db.execSQL(HistorySql.STORE, arrayOf<Any>(id, HistorySql.grams(value)))
            db.execSQL(HistorySql.DONE, arrayOf(id))
        }
        batch.size == 32
    }
}
