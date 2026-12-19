package com.openminis.app.tools

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RepoIndexTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root get() = tmp.root
    private fun source(path: String, text: String) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }
    private fun query(vararg hints: String) = RepoIndex.query(root, hints.toList())
    private fun RepoResult.file(path: String) = files.single { it.relativePath == path }

    @Test fun onlyCodeCountsAndEachCallerVotesOnce() {
        source("lib/Auth.kt", "class AuthEngine\r\nfun renewToken() = 1")
        source("login.kt", "// AuthEngine\rfun login() {\r\n AuthEngine(); AuthEngine()\n renewToken(); renewToken()\n}")
        source("fake.kt", "/* AuthEngine()\n /* nested */\n class Phantom\n */\n" +
            "val quoted = \"renewToken()\\\" AuthEngine()\"\nval raw = \"\"\"\nclass Ghost\nAuthEngine()\n\"\"\"")
        source("fake.py", "# AuthEngine()\n'''\ndef phantom():\n renewToken()\n'''\n")
        val result = query()
        assertEquals("lib/Auth.kt", result.files.first().relativePath)
        assertEquals(2, result.file("lib/Auth.kt").inboundRefs)
        assertTrue(result.file("fake.kt").symbols.isEmpty())
        assertTrue(result.file("fake.py").symbols.isEmpty())
        assertEquals("L3 -> lib/Auth.kt:L1 (AuthEngine)", result.file("login.kt").references)
        assertEquals("<- login.kt:L3 (AuthEngine)", result.file("lib/Auth.kt").referencedBy)
    }

    @Test fun importAliasAndPackageResolveAmbiguousDefinitions() {
        source("one.kt", "package one\nclass Endpoint")
        source("two.kt", "package two\nclass Endpoint")
        source("caller.kt", "package ui\nimport one.Endpoint as Target\nfun openIt() = Target()")
        source("local.kt", "package two\nfun local() = Endpoint()")
        source("unknown.kt", "fun test() = Endpoint()")
        source("explicit.kt", "fun test2() = one.Endpoint()")
        source("unused.kt", "import one.Endpoint\nval constant = 1")
        val result = query()
        assertEquals(2, result.file("one.kt").inboundRefs)
        assertEquals(1, result.file("two.kt").inboundRefs)
        assertNull(result.file("unknown.kt").references)
        assertEquals("L3 -> one.kt:L2 (Endpoint)", result.file("caller.kt").references)
    }

    @Test fun changingOwnersRelinksUnchangedCallersAndReusesFacts() {
        val caller = source("call.kt", "fun test() = First()")
        assertEquals(1, query().parsed)
        val target = source("A.kt", "class First")
        val added = query()
        assertEquals(1, added.parsed)
        assertEquals(1, added.file("A.kt").inboundRefs)
        assertEquals(0, query("First").parsed)
        val old = Files.getLastModifiedTime(target.toPath())
        target.writeText("class Other")
        Files.setLastModifiedTime(target.toPath(), old)
        val changed = query()
        assertEquals(1, changed.parsed)
        assertEquals("Other", changed.file("A.kt").symbols.single().name)
        assertNull(changed.file("call.kt").references)
        caller.writeText("fun test() = Other()")
        assertEquals(1, query().file("A.kt").inboundRefs)
        val moved = File(root, "中文.kt")
        Files.move(target.toPath(), moved.toPath())
        assertEquals(1, query().file("中文.kt").inboundRefs)
        assertTrue(moved.delete())
        val remaining = query()
        assertNull(remaining.files.single().references)
        assertEquals(0, remaining.parsed)
        WorkspaceIndex.clear()
        assertEquals(1, query().parsed)
    }

    @Test fun focusFindsLateChineseDefinitionAndItsCaller() {
        source("模块/工具.kt", (1..33).joinToString("\n") { "fun other$it() = 0" } + "\nfun 刷新凭据() = 1")
        source("ui/登录.kt", "fun 登录() = 刷新凭据()")
        source("noise.kt", (1..16).joinToString("\n") { "class Noise$it" })
        val focused = query("刷新凭据")
        assertEquals(listOf("模块/工具.kt", "ui/登录.kt"), focused.files.take(2).map { it.relativePath })
        assertEquals(34, focused.files.first().symbols.first().lineNumber)
        assertEquals(24, focused.files.first().symbols.size)
        assertEquals("ui/登录.kt", query("./ui/登录.kt").files.first().relativePath)
        assertEquals("noise.kt", query("NOISE.kt").files.first().relativePath)
        val map = RepoMapTool.buildMapForDirectory(root, "/work", listOf("刷新凭据"), maxFiles = 1, maxChars = 200)
        assertTrue(map, "L34: fun 刷新凭据" in map && "ui/登录.kt:L1" in map)
        assertTrue(map.length <= 200)
    }

    @Test fun polyglotDeclarationsAndMixedNewlines() {
        source("api.java", "public class Api {\r public static void startJob() {}\n}")
        source("service.ts", "export type Profile = {}\nexport const fetchData = () => 1\nexport async function sendData() {}")
        source("worker.py", "class Worker:\r\n    async def 处理(self):\n        pass")
        source("tools.go", "type Engine struct {}\nfunc (e Engine) Start() {}")
        source("store.rs", "pub struct Store {}\npub fn load_item() {}")
        source("lib.cpp", "int load_file(int fd) { return 0; }")
        val result = query()
        fun names(file: String) = result.file(file).symbols.map { it.name }
        assertEquals(listOf("Api", "startJob"), names("api.java"))
        assertEquals(listOf("Profile", "fetchData", "sendData"), names("service.ts"))
        assertEquals(listOf("Worker", "处理"), names("worker.py"))
        assertEquals(listOf("Engine", "Start"), names("tools.go"))
        assertEquals(listOf("Store", "load_item"), names("store.rs"))
        assertEquals(listOf("load_file"), names("lib.cpp"))
        assertEquals(listOf(2, 3), RepoMapTool.extractSymbols("// x\rclass Alpha {\r\n fun doThings() {\n}\n").map { it.lineNumber })
    }

    @Test fun pathsAreRelativeAndSpecialFilesAreSkipped() {
        val real = source("目录/中文🚀.kt", "class 服务")
        source("build/skip.kt", "class Skip")
        source(".git/skip.kt", "class Secret")
        source("lib.dat", "class Data")
        source("binary.kt", "class Binary\u0000")
        val large = source("Big.kt", "a".repeat(512 * 1024 + 1))
        val link = File(root, "link.kt")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        assertFalse(RepoMapTool.withinMount(root, File(root, "loop/目录/中文🚀.kt")))
        assertFalse(RepoMapTool.withinMount(root, File(root, "../outside")))
        assertTrue(RepoMapTool.withinMount(root, real))
        assertTrue(RepoMapTool.rankFiles(link).isEmpty())
        assertTrue(RepoMapTool.rankFiles(large).isEmpty())
        assertEquals("中文🚀.kt", RepoMapTool.rankFiles(real).single().relativePath)
        assertEquals("目录/中文🚀.kt", query().files.single().relativePath)
        val map = RepoMapTool.buildMapForDirectory(root, "/var/minis/workspace")
        assertTrue(map, "目录/中文🚀.kt" in map && root.absolutePath !in map)
    }

    @Test fun stableOrderAndHardOutputBudgets() {
        for (i in 69 downTo 0) source("File${i.toString().padStart(2, '0')}.kt", "class Sample$i")
        val files = query().files
        assertEquals(files.sortedBy { it.relativePath }, files)
        assertEquals(files, query().files)
        val map = RepoMapTool.buildMapForDirectory(root, maxFiles = 500, maxChars = 100_000)
        assertEquals(60, map.lineSequence().count { it.endsWith(".kt") })
        for (budget in listOf(0, 2, 77, 101, 155, 1000)) {
            assertTrue(RepoMapTool.buildMapForDirectory(root, maxChars = budget).length <= budget)
        }
        val big = source("many.kt", (1..300).joinToString("\n") { "fun action$it() = \"${"a".repeat(100)}\"" })
        val text = RepoMapTool.buildMapForDirectory(big, maxChars = 1000)
        assertTrue(text, text.length <= 1000 && "partial index" in text && "L1:" in text)
    }

    @Test fun interruptIsPropagatedWithoutConsumingThreadFlag() {
        source("ok.kt", "class Present")
        Thread.currentThread().interrupt()
        try {
            query()
            fail("cancelled scan returned normally")
        } catch (_: CancellationException) {
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals("ok.kt", query().files.single().relativePath)
    }

    @Test fun noCrossRootLeakOrStaleEdgesAfterSubtreeQuery() {
        source("one/Service.kt", "class First")
        source("two/Service.kt", "class Other")
        source("two/Call.kt", "fun call() = First()")
        val a = File(root, "one")
        val b = File(root, "two")
        assertEquals(1, query().file("one/Service.kt").inboundRefs)
        val subtree = RepoIndex.query(b, emptyList())
        assertEquals(0, subtree.parsed)
        assertEquals("Other", subtree.file("Service.kt").symbols.single().name)
        assertNull(subtree.file("Call.kt").references)
        assertEquals(0, RepoMapTool.rankFiles(a).single().inboundRefs)
        assertEquals(1, query().file("one/Service.kt").inboundRefs)
    }

    @Test fun noFalseEdgesForPrivateHelpersOrUnrelatedMembers() {
        source("internal.kt", "package demo\nprivate fun hidden() {}\nobject List\nfun toString() = 0\nfun render() {}")
        source("client.kt", "package demo\nfun work(names: List<String>) { hidden(); names?.toString(); Other.render() }")
        source("external.kt", "package ui\nimport vendor.List\nfun test() = List()")
        assertEquals(0, query().file("internal.kt").inboundRefs)
    }

    @Test fun transitivelyImportantDefinitionsOutrankEqualInboundCounts() {
        source("A.kt", "class Base")
        source("B.kt", "class Middle(val base: Base)")
        source("C.kt", "class Leaf(val middle: Middle)")
        source("D.kt", "class Other")
        source("E.kt", "class Alone(val other: Other)")
        val result = query()
        assertEquals(1, result.file("A.kt").inboundRefs)
        assertEquals(1, result.file("D.kt").inboundRefs)
        assertTrue(result.file("A.kt").score > result.file("D.kt").score)
        assertEquals(listOf("C.kt", "B.kt"), query("Leaf").files.take(2).map { it.relativePath })
    }

    @Test fun typedKotlinReceiverAndExactFocusSelectCorrectMember() {
        source("one.kt", "package one\nclass Service {\n fun refreshAll() {}\n fun refresh() {}\n}")
        source("two.kt", "package two\nclass Service {\n fun refresh() {}\n}")
        source("ui.kt", "package ui\nimport one.Service as Client\nclass UI(val api: Client) {\n fun update() = api.refresh()\n}")
        val result = query("refresh")
        assertEquals(2, result.file("one.kt").inboundRefs)
        assertEquals(0, result.file("two.kt").inboundRefs)
        assertEquals("refresh", result.file("one.kt").symbols.first().name)
        assertEquals("L4 -> one.kt:L4 (refresh)", result.file("ui.kt").references)
    }

    @Test fun rankingReuseRequiresSameFocusAndFileSet() {
        val provider = source("a.kt", "class Alpha")
        val call = source("b.kt", "fun invokeAlpha() = Alpha()")
        val first = query("Alpha")
        assertSame(first.files, query("Alpha").files)
        assertEquals("b.kt", query("invokeAlpha").files.first().relativePath)
        val current = query("Alpha")
        assertNotSame(first.files, current.files)
        assertTrue(call.delete())
        val deleted = query("Alpha")
        assertEquals(0, deleted.parsed)
        assertEquals(0, deleted.files.single().inboundRefs)
        assertNull(deleted.files.single().referencedBy)
        provider.writeText("class Other")
        assertEquals("Other", query("Alpha").files.single().symbols.single().name)
        WorkspaceIndex.clear()
        assertEquals(1, query("Alpha").parsed)
        val nested = source("sub/a.kt", "class Nested").parentFile!!
        assertEquals("Nested", RepoIndex.query(nested, listOf("Alpha")).files.single().symbols.single().name)
        assertEquals(2, query("Alpha").files.size)
    }

    @Test fun repeatedReferencesRetainOriginalSymbolsAndLocations() {
        for (i in 0 until 120) source("Test$i.kt", buildString {
            append("class Unit$i {\n")
            repeat(600) { j -> append("    val local$j = Unit${(i + 1) % 120}().getData()\n") }
            append("}\n")
        })
        val result = query()
        assertEquals(120, result.files.size)
        for (i in 0 until 120) {
            val file = result.file("Test$i.kt")
            assertEquals("Unit$i", file.symbols.single().name)
            assertEquals(1, file.symbols.single().lineNumber)
            assertEquals(1, file.inboundRefs)
            assertEquals("L2 -> Test${(i + 1) % 120}.kt:L1 (Unit${(i + 1) % 120})", file.references)
        }
    }
}
