package com.openminis.app.tools

import android.content.Context
import com.openminis.app.sandbox.root.RootSandboxManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/** Share only overlapping queries. Completed results cannot outlive a write or a session. */
internal object SearchScheduler {
    private val maxScans = minOf(Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
        (Runtime.getRuntime().maxMemory() / (80L shl 20)).toInt().coerceIn(1, 4))
    private val permits = Semaphore(maxScans)
    private val pending = ConcurrentHashMap<List<Any>, CompletableDeferred<ToolExecutionResult>>()

    suspend fun execute(argsJson: String, session: String, context: Context): ToolExecutionResult {
        val args = try { JSONObject(argsJson) } catch (_: org.json.JSONException) {
            return FileSearchTool.execute(argsJson, session, context)
        }
        val key = listOf(session, RootSandboxManager.isRootActive, args.optString("path", ""),
            args.optString("glob", ""), args.optString("pattern", ""), args.optBoolean("ignore_case"),
            args.optBoolean("literal"), args.optBoolean("include_hidden"), args.optInt("max_results", 50))
        val result = coalesce(key) {
            runInterruptible(Dispatchers.IO) { FileSearchTool.execute(argsJson, session, context) }
        }
        return result.copy(toolTitle = args.optString("tool_title", FileSearchTool.NAME))
    }

    internal suspend fun coalesce(key: List<Any>, block: suspend () -> ToolExecutionResult): ToolExecutionResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            val task = CompletableDeferred<ToolExecutionResult>()
            val other = pending.putIfAbsent(key, task)
            if (other != null) {
                currentToolClock()?.route = "shared"
                try { return other.await() } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue // Only the leader was cancelled. Re-elect a caller.
                }
            }
            try {
                val waiting = System.nanoTime()
                val result = permits.withPermit {
                    currentToolClock()?.apply {
                        queued((System.nanoTime() - waiting) / 1_000_000L)
                        route = "file_search"
                    }
                    block()
                }
                pending.remove(key, task)
                task.complete(result)
                return result
            } catch (t: Throwable) {
                pending.remove(key, task)
                task.completeExceptionally(t)
                throw t
            }
        }
    }
}
