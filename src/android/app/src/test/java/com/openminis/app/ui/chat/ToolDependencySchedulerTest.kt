package com.openminis.app.ui.chat

import com.openminis.app.agent.ToolLoopDetector
import com.openminis.app.data.model.AgentContentPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToolDependencySchedulerTest {
    private val scheduler = ToolDependencyScheduler
    private val root = "/var/minis/workspace"
    private fun file(name: String, path: String) = Triple("id-$path", name, JSONObject().put("path", path))
    private fun shell(command: String, delay: Int = 0) =
        Triple("shell", "shell_execute", JSONObject().put("command", command).put("delay", delay))
    private fun tool(name: String) = Triple(name, name, JSONObject())
    private fun early(vararg calls: Triple<String, String, JSONObject>) =
        scheduler.canStartEarly(calls.toList(), false, false)
    private fun accesses(vararg calls: Triple<String, String, JSONObject>) =
        calls.map { (_, name, args) -> scheduler.access(name, args) }

    @Test fun earlyReadsRespectPriorWritesAndTreeBoundaries() {
        val write = file("file_write", "$root/src/./main//a b.png")
        assertFalse(early(write, file("read_image", "minis://workspace/src/main/a%20b.png")))
        assertFalse(early(write, file("file_read", "$root/src/tmp/../main/a b.png")))
        assertFalse(early(write, file("file_search", "$root/src/")))
        assertFalse(early(write, tool("repo_map")))
        assertFalse(early(write, tool("file_search")))
        assertTrue(early(write, file("file_search", "$root/src2")))
        assertTrue(early(write, file("file_read", "$root/src/main/b")))
        assertTrue(early(file("file_edit", "/tmp/x"), tool("repo_map")))
        assertFalse(early(tool("file_edit"), file("file_read", "/tmp/x")))
        assertFalse(early(tool("unknown"), tool("memory_get")))
        assertFalse(early(tool("memory_write"), tool("memory_get")))
        assertFalse(early(file("file_edit", "/var/minis/memory/a"), tool("memory_get")))
        assertTrue(early(write, tool("memory_get")))
    }

    @Test fun onlyStrictHostReadsCanSpeculate() {
        val read = shell("cat $root/a")
        val other = file("file_read", "$root/b")
        assertTrue(early(read))
        assertTrue(early(file("file_write", "$root/b"), read))
        assertFalse(early(file("file_edit", "$root/a"), read))
        assertFalse(scheduler.canStartEarly(listOf(read), true, false))
        assertFalse(scheduler.canStartEarly(listOf(read), false, true))
        for (opaque in listOf(shell("cat $root/a", 1), shell("cat $root/a > $root/b"),
            shell("cat $root/a && echo ok"), shell("cat $root/../a"), shell("anything"))) {
            assertFalse(early(opaque))
            assertFalse(early(opaque, other))
            assertFalse(early(opaque, read))
            assertEquals(listOf(emptyList<Int>(), listOf(0), listOf(1)),
                scheduler.dependencies(accesses(other, opaque, read)))
        }
    }

    @Test fun browserAndAgentStateAreIsolatedFromUnrelatedReads() {
        val browser = tool("browser_use")
        val agent = tool("subagent_task")
        val status = tool("agent_status")
        val other = file("file_read", "$root/b")
        assertTrue(early(browser, other))
        assertFalse(early(browser, file("read_image", "minis://browser/image.png")))
        val deps = scheduler.dependencies(accesses(browser, agent, other, browser, agent, status))
        assertEquals(listOf(0), deps[3])
        assertTrue(deps[4].isEmpty())
        assertEquals(setOf(1, 4), deps[5].toSet())
        assertEquals(listOf(0), scheduler.dependencies(accesses(tool("ask_user"), tool("ask_user")))[1])
    }

    @Test fun readersFanOutThenWriterWaitsForBothAndNextReadSeesEdit() = runTest {
        val r = file("file_read", "/a")
        val w = file("file_write", "/a")
        val calls = accesses(r, r, w, file("file_edit", "/a"), r)
        val start = LongArray(calls.size)
        var version = 0
        val observed = scheduler.execute(calls) { i ->
            start[i] = testScheduler.currentTime
            delay(listOf(30L, 80L, 40L, 20L, 10L)[i])
            if (i == 2 || i == 3) version++
            version
        }
        assertEquals(listOf(0, 0, 1, 2, 2), observed)
        assertEquals(listOf(0L, 0L, 80L, 120L, 140L), start.toList())
    }

    @Test fun shortBranchContinuesWhileSlowReadRunsAndCommitPreservesIds() = runTest {
        val calls = accesses(file("file_read", "/slow"), file("file_write", "/a"),
            file("file_read", "/a"), file("file_edit", "/a"))
        val costs = listOf(300L, 60L, 70L, 50L)
        val ids = listOf("slow", "call", "call-2", "edit")
        val finished = mutableListOf<String>()
        val detector = ToolLoopDetector()
        val slots = Semaphore(2)
        val results = scheduler.execute(calls) { i ->
            slots.withPermit {
                delay(costs[i])
                finished.add(ids[i])
                ToolBatchResult(AgentContentPart.ToolResult(ids[i], "test", "out$i"), emptyMap())
            }
        }
        assertTrue(detector.historySnapshot().isEmpty())
        assertEquals(ids, results.map { it.commit(detector).id })
        assertEquals(ids, detector.historySnapshot().map { it.toolCallId })
        assertEquals(listOf("call", "call-2", "edit", "slow"), finished)
        val dag = testScheduler.currentTime
        val serial = costs.sum()
        val waves = maxOf(costs[0], costs[1]) + costs[2] + costs[3]
        assertEquals(480L, serial)
        assertEquals(420L, waves)
        assertEquals(300L, dag)
    }

    @Test fun dependenciesDoNotHoldPermitsAndLimitsArePerBatch() = runTest {
        val calls = accesses(file("file_write", "/a"), file("file_read", "/a"),
            file("file_write", "/b"), file("file_read", "/c"))
        for (limit in 1..3) {
            val slots = Semaphore(limit)
            var active = 0
            var peak = 0
            val starts = LongArray(calls.size)
            val base = testScheduler.currentTime
            scheduler.execute(calls) { index ->
                slots.withPermit {
                    starts[index] = testScheduler.currentTime - base
                    active++
                    peak = maxOf(peak, active)
                    delay(50)
                    active--
                }
            }
            assertEquals(limit, peak)
            assertTrue(starts[1] >= 50L)
            if (limit >= 2) assertEquals(0L, starts[2])
        }
    }

    @Test fun cancellingOneAttemptDoesNotStartItsSuccessorOrBlockRetry() = runTest {
        val calls = accesses(file("file_write", "/a"), file("file_read", "/a"))
        val entered = CompletableDeferred<Unit>()
        val started = mutableListOf<Int>()
        val first = launch {
            scheduler.execute<Unit>(calls) { i ->
                started.add(i)
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        val independent = async { scheduler.execute(calls) { it } }
        assertEquals(listOf(0, 1), independent.await())
        first.cancelAndJoin()
        assertEquals(listOf(0), started)
        assertEquals(listOf(0, 1), scheduler.execute(calls) { it })
    }

    @Test fun failedToolResultReleasesDependencyAndKeepsRepairNote() = runTest {
        val calls = accesses(file("file_write", "/a"), file("file_read", "/a"))
        val detector = ToolLoopDetector()
        val completed = scheduler.execute(calls) { i ->
            ToolBatchResult(AgentContentPart.ToolResult("c$i", "test", "output", isError = i == 0),
                emptyMap(), truncationRepairTag = if (i == 1) "truncation+noop" else null, blocked = i == 0)
        }.map { it.commit(detector) }
        assertTrue(completed.first().isError)
        assertTrue(completed.last().content.contains("truncation+noop"))
        assertEquals(listOf("c0", "c1"), detector.historySnapshot().map { it.toolCallId })
    }

    @Test fun earlyHitAndMissUseOneSharedSlotWithoutReplayingAHit() = runTest {
        val slots = Semaphore(1)
        var misses = 0
        var dispatches = 0
        for (value in listOf("hit", null)) {
            // The worker starts waiting before the speculative coroutine even has a permit.
            val early = async<Result<String?>> {
                slots.withPermit {
                    delay(40)
                    Result.success(value)
                }
            }
            val result = scheduler.executeOnce(slots, early, { misses++ }) {
                dispatches++
                delay(10)
                "fallback"
            }
            assertEquals(value ?: "fallback", result)
        }
        assertEquals(1, misses)
        assertEquals(1, dispatches)
        assertEquals(90L, testScheduler.currentTime)
        assertEquals(1, slots.availablePermits)
    }

    @Test fun speculativeFailureAndCancellationNeverRedispatch() = runTest {
        val slots = Semaphore(1)
        val failed = CompletableDeferred<Result<String?>>()
        val failure = IllegalStateException("read failed")
        failed.complete(Result.failure(failure))
        val cancelled = CompletableDeferred<Result<String?>>()
        cancelled.cancel()
        var retries = 0
        for (early in listOf(failed, cancelled)) {
            val thrown = runCatching {
                scheduler.executeOnce(slots, early, { retries++ }) {
                    retries++
                    "again"
                }
            }.exceptionOrNull()
            if (early === failed) assertTrue(thrown === failure)
            else assertTrue(thrown is kotlinx.coroutines.CancellationException)
        }
        assertEquals(0, retries)
        assertEquals(1, slots.availablePermits)
    }
    @Test fun unrelatedReadOverlapsStreamButDependentReadObservesCommittedWrite() = runTest {
        val write = file("file_write", "/a")
        val dependent = file("file_read", "/a")
        val independent = file("file_read", "/b")
        val slots = Semaphore(2)
        val calls = listOf(write, dependent, independent)
        var contents = "old"
        val executions = IntArray(3)
        val speculative = calls.indices.map { i ->
            if (!scheduler.canStartEarly(calls.take(i + 1), false, false)) null
            else async<Result<String?>> {
                slots.withPermit {
                    executions[i]++
                    delay(200)
                    Result.success(if (i == 1) contents else "independent")
                }
            }
        }
        delay(150) // stream tail
        val output = scheduler.execute(accesses(write, dependent, independent)) { i ->
            scheduler.executeOnce(slots, speculative[i], {}) {
                executions[i]++
                delay(if (i == 0) 80L else 20L)
                if (i == 0) contents = "new"
                contents
            }
        }
        assertEquals(listOf("new", "new", "independent"), output)
        assertEquals(listOf(1, 1, 1), executions.toList())
        assertEquals(250L, testScheduler.currentTime) // 350 ms if both reads waited for stream end
    }
}
