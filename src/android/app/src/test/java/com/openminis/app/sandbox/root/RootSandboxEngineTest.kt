package com.openminis.app.sandbox.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RootSandboxEngineTest {

    // -------------------------------------------------------------------------
    // RootPathResolver
    // -------------------------------------------------------------------------

    @Test
    fun rootPathResolver_mapsHostAndDirectAndroidPrefixesAndLeavesRootfsNull() {
        assertEquals("/", RootPathResolver.resolveHostTargetPath("/host"))
        assertEquals("/etc/hosts", RootPathResolver.resolveHostTargetPath("/host/etc/hosts"))
        assertEquals("/system/build.prop", RootPathResolver.resolveHostTargetPath("/system/build.prop"))
        assertEquals("/data/data/com.foo/db", RootPathResolver.resolveHostTargetPath("/data/data/com.foo/db"))

        assertNull(RootPathResolver.resolveHostTargetPath("/var/minis/workspace/a.txt"))
        assertNull(RootPathResolver.resolveHostTargetPath("/root/test.sh"))

        assertTrue(RootPathResolver.isAndroidHostPath("/host/etc/hosts"))
        assertTrue(RootPathResolver.isAndroidHostPath("/sdcard/Download/a.bin"))
        assertFalse(RootPathResolver.isAndroidHostPath("/var/minis/workspace/a.txt"))
        assertFalse(RootPathResolver.isAndroidHostPath("/root/test.sh"))
    }

    @Test
    fun rootPathResolver_normalizesDotDotTraversalAndResolvesRootfsFiles() {
        assertEquals(
            "/etc/hosts",
            RootPathResolver.resolveHostTargetPath("/host/foo/../etc/./hosts"),
        )
        assertEquals(
            "/system/build.prop",
            RootPathResolver.resolveHostTargetPath("/system/bin/../build.prop"),
        )
        assertEquals(
            "/data/local/tmp",
            RootPathResolver.resolveHostTargetPath("/root/../data/local//tmp/"),
        )
        // Escaping /system via .. lands at "/", which is Alpine rootfs root, not a direct host prefix.
        assertNull(RootPathResolver.resolveHostTargetPath("/system/.."))
        assertNull(RootPathResolver.resolveHostTargetPath("/host/../root/test.sh"))

        val rootfs = File("/tmp/fake-rootfs")
        val hostResolved = RootPathResolver.resolveForRootMode("/host/etc/hosts", rootfs)
        assertTrue(hostResolved.isAndroidHostPath)
        assertEquals(File("/etc/hosts"), hostResolved.hostFile)
        assertEquals("/host/etc/hosts", hostResolved.normalizedLinuxPath)

        val guestResolved = RootPathResolver.resolveForRootMode("/root/test.sh", rootfs)
        assertFalse(guestResolved.isAndroidHostPath)
        assertEquals(File(rootfs, "root/test.sh"), guestResolved.hostFile)
        assertEquals("/root/test.sh", guestResolved.normalizedLinuxPath)
    }

    // -------------------------------------------------------------------------
    // RootSandboxManager.selectBestProvider & ExternalTempRootRegistry
    // -------------------------------------------------------------------------

    private class FakeRootProvider(
        override val id: String,
        override val displayName: String,
        override val priority: Int,
        private val probeFn: () -> RootProbeResult,
    ) : RootProvider {
        override fun probe(): RootProbeResult = probeFn()
        override fun buildRootCommand(shellScript: String, globalMountNamespace: Boolean): List<String> =
            listOf("/sbin/su", "-c", shellScript)

        override fun exec(shellScript: String, timeoutMs: Long, globalMountNamespace: Boolean): RootExecResult =
            RootExecResult(0, "ok", "")
    }

    @Test
    fun selectBestProvider_picksHighestPriorityAvailableUidZeroProvider() {
        val unavailableTop = FakeRootProvider("top_missing", "Missing", priority = 300) {
            RootProbeResult(available = false, uid = -1, error = "not found")
        }
        val nonRootHigh = FakeRootProvider("shell_uid", "Shell", priority = 250) {
            RootProbeResult(available = true, uid = 2000, backendLabel = "ADB Shell")
        }
        val throwingHigh = FakeRootProvider("throwing", "Broken", priority = 220) {
            throw IllegalStateException("boom")
        }
        val validMagisk = FakeRootProvider("magisk", "Magisk", priority = 100) {
            RootProbeResult(
                available = true,
                uid = 0,
                suPath = "/sbin/su",
                selinuxContext = "u:r:magisk:s0",
                backendLabel = "Magisk",
            )
        }
        val validSui = FakeRootProvider("sui", "Sui", priority = 80) {
            RootProbeResult(available = true, uid = 0, suPath = "sui", backendLabel = "Sui (Root)")
        }

        val winner = RootSandboxManager.selectBestProvider(
            listOf(validSui, nonRootHigh, unavailableTop, validMagisk, throwingHigh),
        )
        assertNotNull(winner)
        assertEquals("magisk", winner!!.first.id)
        assertEquals(0, winner.second.uid)
        assertEquals("Magisk", winner.second.backendLabel)
    }

    @Test
    fun selectBestProvider_returnsNullWhenNoProviderGrantsUidZero() {
        val p1 = FakeRootProvider("p1", "P1", priority = 100) {
            RootProbeResult(available = false, uid = -1)
        }
        val p2 = FakeRootProvider("p2", "P2", priority = 90) {
            RootProbeResult(available = true, uid = 1000)
        }
        assertNull(RootSandboxManager.selectBestProvider(listOf(p1, p2)))
    }

    @Test
    fun selectBestProvider_respectsExternalTempRootRegistryPriorityOverride() {
        val tempId = "test_temp_root_override"
        val tempRoot = FakeRootProvider(tempId, "TempRoot", priority = 500) {
            RootProbeResult(
                available = true,
                uid = 0,
                suPath = "/data/local/tmp/temproot",
                backendLabel = "TempRoot",
            )
        }
        val standardSu = FakeRootProvider("su_binary", "su", priority = 100) {
            RootProbeResult(available = true, uid = 0, suPath = "/sbin/su", backendLabel = "Magisk")
        }

        try {
            ExternalTempRootRegistry.register(tempRoot)
            val candidates = ExternalTempRootRegistry.providers() + listOf(standardSu)
            val winner = RootSandboxManager.selectBestProvider(candidates)
            assertNotNull(winner)
            assertEquals(tempId, winner!!.first.id)
            assertEquals("TempRoot", winner.second.backendLabel)
        } finally {
            ExternalTempRootRegistry.unregister(tempId)
        }
    }

    // -------------------------------------------------------------------------
    // RootChrootEngine
    // -------------------------------------------------------------------------

    @Test
    fun shellQuote_escapesSingleQuotesSpacesAndSpecialChars() {
        assertEquals("''", RootChrootEngine.shellQuote(""))
        assertEquals("'hello world'", RootChrootEngine.shellQuote("hello world"))
        assertEquals("'it'\"'\"'s fine'", RootChrootEngine.shellQuote("it's fine"))
        assertEquals(
            "'\$HOME \"quoted\" ; rm -rf /'",
            RootChrootEngine.shellQuote("\$HOME \"quoted\" ; rm -rf /"),
        )
    }

    @Test
    fun buildRootExecArgs_containsRootfsHostBindsSessionMountsAndGuestArgs() {
        val rootfsDir = File("/data/user/0/com.openminis.app/files/alpine")
        val sessionMounts = linkedMapOf(
            "/var/minis/workspace" to "/data/user/0/com.openminis.app/files/sessions/s1/workspace",
            "/var/minis/mounts/downloads" to "/sdcard/Download",
        )
        val guestArgs = listOf("/bin/sh", "-c", "id && ls /host")
        val env = linkedMapOf("HOME" to "/root", "MINIS_ROOT_SANDBOX" to "1")

        val args = RootChrootEngine.buildRootExecArgs(
            rootExecBinary = "/data/app/lib/arm64/libminis_root_exec.so",
            rootfsDir = rootfsDir,
            sessionBindMounts = sessionMounts,
            guestArgs = guestArgs,
            env = env,
            cwd = "/var/minis/workspace",
            offloadCliHostPath = "/data/app/lib/arm64/libminis_offload_cli.so",
        )

        fun hasFlagPair(flag: String, value: String): Boolean {
            for (i in 0 until args.size - 1) {
                if (args[i] == flag && args[i + 1] == value) return true
            }
            return false
        }

        assertEquals("/data/app/lib/arm64/libminis_root_exec.so", args.first())
        assertTrue(hasFlagPair("--rootfs", rootfsDir.absolutePath))
        assertTrue(hasFlagPair("--cwd", "/var/minis/workspace"))
        assertTrue(hasFlagPair("--rbind", "/dev:/dev"))
        assertTrue(hasFlagPair("--bind", "/:/host"))
        assertTrue(
            hasFlagPair(
                "--bind",
                "/data/user/0/com.openminis.app/files/sessions/s1/workspace:/var/minis/workspace",
            ),
        )
        assertTrue(
            hasFlagPair(
                "--opt-bind",
                "/sdcard/Download:/var/minis/mounts/downloads",
            ),
        )
        assertTrue(hasFlagPair("--env", "MINIS_ROOT_SANDBOX=1"))

        val separatorIdx = args.indexOf("--")
        assertTrue("Expected '--' separator before guestArgs", separatorIdx >= 0)
        assertEquals(guestArgs, args.subList(separatorIdx + 1, args.size))
    }

    @Test
    fun buildShellFallbackScript_containsChrootUnshareAndMounts() {
        val script = RootChrootEngine.buildShellFallbackScript(
            rootfsDir = File("/data/local/alpine"),
            sessionBindMounts = mapOf("/var/minis/workspace" to "/data/local/ws"),
            guestArgs = listOf("/bin/sh", "-c", "echo hi"),
            env = mapOf("HOME" to "/root", "MINIS_ROOT_SANDBOX" to "1"),
            cwd = "/root",
        )

        assertTrue(script.contains("unshare -m"))
        assertTrue(script.contains("chroot"))
        assertTrue(script.contains("bind_dir /dev /dev"))
        assertTrue(script.contains("bind_dir / /host"))
        assertTrue(script.contains("/var/minis/workspace"))
        assertTrue(script.contains("MINIS_ROOT_SANDBOX"))
    }

    // ── RootSandboxPromptBuilder ─────────────────────────────────────────

    @Test
    fun promptBuilder_standardProotModePreservesUpstreamWording() {
        val snap = RootSandboxSnapshot(status = SandboxRuntimeStatus.STANDARD_PROOT)

        assertFalse(RootSandboxPromptBuilder.isRootActive(snap))
        assertEquals("Alpine Linux via PRoot, aarch64", RootSandboxPromptBuilder.identityEnvironmentPhrase(snap))
        assertEquals("Alpine Linux, aarch64", RootSandboxPromptBuilder.helperEnvironmentPhrase(snap))
        assertTrue(RootSandboxPromptBuilder.networkAndIcmpGuideline(snap).contains("ICMP is blocked by the PRoot sandbox"))
        assertEquals("", RootSandboxPromptBuilder.fileToolsRootScopeSuffix(snap))
        assertEquals("", RootSandboxPromptBuilder.packetCaptureToolBullet(snap, isHelper = false))
        assertEquals("", RootSandboxPromptBuilder.androidRootCliBullet(snap))
        assertEquals("", RootSandboxPromptBuilder.buildRootDifferencesSection(snap, isHelper = false))
    }

    @Test
    fun promptBuilder_activeRootModeSwitchesEnvironmentAndDocumentsDifferences() {
        val snap = RootSandboxSnapshot(
            status = SandboxRuntimeStatus.ACTIVE_ROOT,
            providerId = "su_binary",
            providerName = "Magisk su",
            suPath = "/sbin/su",
            uid = 0,
            selinuxContext = "u:r:magisk:s0",
            hostRootMounted = true,
        )

        assertTrue(RootSandboxPromptBuilder.isRootActive(snap))
        assertTrue(RootSandboxPromptBuilder.identityEnvironmentPhrase(snap).contains("real uid=0"))
        assertFalse(RootSandboxPromptBuilder.identityEnvironmentPhrase(snap).contains("PRoot"))
        assertTrue(RootSandboxPromptBuilder.helperEnvironmentPhrase(snap).contains("real uid=0"))
        assertTrue(RootSandboxPromptBuilder.shellExecuteIntro(snap).contains("CAP_NET_RAW"))
        assertTrue(RootSandboxPromptBuilder.networkAndIcmpGuideline(snap).contains("PRoot restrictions do NOT apply"))
        assertFalse(RootSandboxPromptBuilder.networkAndIcmpGuideline(snap).contains("ICMP is blocked"))
        assertTrue(RootSandboxPromptBuilder.packetCaptureToolBullet(snap, isHelper = false).contains("packet_capture"))
        assertEquals("", RootSandboxPromptBuilder.packetCaptureToolBullet(snap, isHelper = true))
        assertTrue(RootSandboxPromptBuilder.androidRootCliBullet(snap).contains("android-root-cli"))

        val diffSection = RootSandboxPromptBuilder.buildRootDifferencesSection(snap, isHelper = false)
        assertTrue(diffSection.contains("<root_sandbox>"))
        assertTrue(diffSection.contains("Magisk su"))
        assertTrue(diffSection.contains("/host"))
        assertTrue(diffSection.contains("/system"))
        assertTrue(diffSection.contains("remount-rw"))
        assertTrue(diffSection.contains("host-exec"))
        assertTrue(diffSection.contains("packet_capture"))
        assertTrue(diffSection.contains("OPENMINIS_MITM"))
    }
}
