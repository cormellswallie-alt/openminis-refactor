package com.openminis.app.ui.chat

import com.openminis.app.sandbox.HostReadCommand
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.URLDecoder
import java.util.BitSet

/** A turn owns its graph. No locks, paths or jobs are shared across sessions or retries. */
internal object ToolDependencyScheduler {
    private const val WORKSPACE = "/var/minis/workspace"
    private const val MEMORY = "/var/minis/memory"
    private const val BROWSER = "/var/minis/browser"
    private const val OFFLOADS = "/var/minis/offloads"

    // A path covers itself and its descendants. Non-file resources use separate keys.
    internal class Access(
        private val reads: List<String> = emptyList(),
        private val writes: List<String> = emptyList(),
        private val barrier: Boolean = false,
    ) {
        fun conflicts(other: Access): Boolean = barrier || other.barrier ||
            overlaps(writes, other.reads) || overlaps(reads, other.writes) || overlaps(writes, other.writes)

        private fun overlaps(a: List<String>, b: List<String>): Boolean = a.any { x ->
            b.any { y -> x == y || containsPath(x, y) || containsPath(y, x) }
        }

        private fun containsPath(parent: String, child: String): Boolean =
            child.startsWith('/') && child.startsWith(parent) &&
                (parent == "/" || child.getOrNull(parent.length) == '/')
    }

    private fun read(path: String) = Access(reads = listOf(path))
    private fun write(path: String) = Access(writes = listOf(path))

    // Never resolve a sandbox path against the Android process's working directory.
    // Unresolved paths cover the filesystem, including a write awaiting JSON repair.
    private fun path(raw: String): String {
        val absolute = if (raw.startsWith("minis://")) {
            try {
                "/var/minis/" + URLDecoder.decode(raw.removePrefix("minis://"), "UTF-8")
            } catch (_: IllegalArgumentException) {
                return "/"
            }
        } else raw
        if (!absolute.startsWith('/') || '\u0000' in absolute) return "/"
        val parts = ArrayList<String>()
        for (part in absolute.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/", prefix = "/")
    }

    private fun hostRead(args: JSONObject) = if (args.optInt("delay", 0) == 0) {
        HostReadCommand.parse(args.optString("command", ""))
    } else null

    fun access(name: String, args: JSONObject): Access = when (name) {
        "file_read", "read_image" -> read(path(args.optString("path", "")))
        "file_write", "file_edit" -> write(path(args.optString("path", "")))
        "file_search", "repo_map" -> read(path(args.optString("path", "").trim().ifEmpty { WORKSPACE }))
        "memory_get" -> read(MEMORY)
        "memory_write" -> write(MEMORY)
        "shell_execute" -> hostRead(args)?.let { read(it.path) } ?: write("/")
        "browser_use" -> {
            val url = args.optString("url", "")
            // The active tab is implicit. Browser calls can also produce files for later tools.
            Access(
                reads = if (url.startsWith("minis://")) listOf(path(url)) else emptyList(),
                writes = listOf(BROWSER, OFFLOADS),
            )
        }
        "packet_capture" -> write("/var/minis/shared/captures")
        "update_steps", "ask_user" -> write(name)
        "subagent_task", "delegate_task", "agent_status" -> {
            // Independent delegations can run together. Status/control observes earlier launches.
            val action = args.optString("action", "").trim().lowercase()
            if (name != "agent_status" && (action.isEmpty() || action == "delegate")) read("agents")
            else write("agents")
        }
        else -> Access(barrier = true) // finish_goal and unknown side effects
    }

    /** The call is already in calls. No pending writer can run before stream commit. */
    fun canStartEarly(
        calls: List<Triple<String, String, JSONObject>>,
        isScriptedTurn: Boolean,
        helperWrapUpInjected: Boolean,
    ): Boolean {
        if (isScriptedTurn || helperWrapUpInjected || calls.isEmpty()) return false
        val (_, name, args) = calls.last()
        if (name == "shell_execute") {
            if (hostRead(args) == null) return false
        } else if (!EarlyToolDispatchPolicy.isEligible(name, isScriptedTurn, helperWrapUpInjected)) return false
        val candidate = access(name, args)
        for (i in 0 until calls.lastIndex) {
            val (_, previous, input) = calls[i]
            if (previous in EarlyToolDispatchPolicy.READ_ONLY_TOOLS) continue
            if (candidate.conflicts(access(previous, input))) return false
        }
        return true
    }

    /** Only keep direct edges. A later conflicting predecessor already waits for its ancestors. */
    internal fun dependencies(accesses: List<Access>): List<List<Int>> {
        val ancestors = ArrayList<BitSet>(accesses.size)
        return accesses.mapIndexed { i, current ->
            val covered = BitSet(i)
            val direct = mutableListOf<Int>()
            for (j in i - 1 downTo 0) {
                if (!covered[j] && current.conflicts(accesses[j])) {
                    direct.add(j)
                    covered.set(j)
                    covered.or(ancestors[j])
                }
            }
            ancestors.add(covered)
            direct
        }
    }

    /** A host miss is the only speculative outcome that permits normal dispatch. Waiting for
     * an early job must never borrow a permit from the same pool that job needs to run. */
    suspend fun <T : Any> executeOnce(
        slots: Semaphore,
        early: Deferred<Result<T?>>?,
        onMiss: () -> Unit,
        dispatch: suspend () -> T,
    ): T {
        if (early != null) {
            early.await().getOrThrow()?.let { return it }
            onMiss()
        }
        return slots.withPermit {
            currentCoroutineContext().ensureActive()
            dispatch()
        }
    }

    /** Await dependencies outside the shared execution semaphore. No wave-wide join. */
    suspend fun <T> execute(accesses: List<Access>, run: suspend (Int) -> T): List<T> = coroutineScope {
        val jobs = ArrayList<Deferred<T>>(accesses.size)
        dependencies(accesses).forEachIndexed { index, predecessors ->
            val before = predecessors.map { jobs[it] }
            jobs.add(async {
                for (job in before) job.await()
                currentCoroutineContext().ensureActive()
                run(index)
            })
        }
        jobs.awaitAll() // input order, even for already-finished speculative reads
    }
}
