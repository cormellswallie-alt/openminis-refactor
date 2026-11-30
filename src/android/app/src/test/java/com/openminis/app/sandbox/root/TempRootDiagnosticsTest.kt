package com.openminis.app.sandbox.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TempRootDiagnosticsTest {

    // -------------------------------------------------------------------------
    // parseKernelVersion
    // -------------------------------------------------------------------------

    @Test
    fun parseKernelVersion_detectsGki61Android14() {
        val info = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        assertEquals("6.1.75-android14-11-g1234", info.raw)
        assertEquals(6, info.major)
        assertEquals(1, info.minor)
        assertEquals(75, info.patch)
        assertTrue(info.isGki)
        assertEquals("android14-6.1", info.gkiBranch)
    }

    @Test
    fun parseKernelVersion_detectsGki515Android13AndGenericGki() {
        val android13 = TempRootDiagnostics.parseKernelVersion("5.15.123-android13-8-00001-g9f8e7d")
        assertEquals(5, android13.major)
        assertEquals(15, android13.minor)
        assertEquals(123, android13.patch)
        assertTrue(android13.isGki)
        assertEquals("android13-5.15", android13.gkiBranch)

        val genericGki = TempRootDiagnostics.parseKernelVersion("5.15.74-gki-g55aa11")
        assertEquals(5, genericGki.major)
        assertEquals(15, genericGki.minor)
        assertEquals(74, genericGki.patch)
        assertTrue(genericGki.isGki)
        assertEquals("5.15", genericGki.gkiBranch)
    }

    @Test
    fun parseKernelVersion_detectsNonGki419AndMalformedInput() {
        val legacy = TempRootDiagnostics.parseKernelVersion("4.19.157-perf-g123456")
        assertEquals(4, legacy.major)
        assertEquals(19, legacy.minor)
        assertEquals(157, legacy.patch)
        assertFalse(legacy.isGki)
        assertEquals("4.19", legacy.gkiBranch)

        val malformed = TempRootDiagnostics.parseKernelVersion("invalid-kernel-string")
        assertEquals("invalid-kernel-string", malformed.raw)
        assertEquals(0, malformed.major)
        assertEquals(0, malformed.minor)
        assertEquals(0, malformed.patch)
        assertFalse(malformed.isGki)
        assertEquals("", malformed.gkiBranch)

        val empty = TempRootDiagnostics.parseKernelVersion("   ")
        assertEquals("", empty.raw)
        assertEquals(0, empty.major)
        assertFalse(empty.isGki)
        assertEquals("", empty.gkiBranch)
    }

    // -------------------------------------------------------------------------
    // evaluateProjects
    // -------------------------------------------------------------------------

    @Test
    fun evaluateProjects_unlockedBlGki61RecommendsKernelSuNextAndMagisk() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            bootloaderUnlocked = true,
            rootActive = false,
            shizukuReady = false,
        )

        val byId = projects.associateBy { it.id }
        assertEquals(CompatibilityMatchLevel.RECOMMENDED, byId["kernelsu_next"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.RECOMMENDED, byId["magisk_temp_boot"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.COMPATIBLE, byId["apatch"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.INFO_ONLY, byId["awesome_android_root"]?.matchLevel)

        // Verify sorted order by CompatibilityMatchLevel
        val ordinals = projects.map { it.matchLevel.ordinal }
        assertEquals(ordinals.sorted(), ordinals)
    }

    @Test
    fun evaluateProjects_lockedBlNonRootRecommendsShizukuAndMarksMagiskConditional() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            bootloaderUnlocked = false,
            rootActive = false,
            shizukuReady = false,
        )

        val byId = projects.associateBy { it.id }
        assertEquals(CompatibilityMatchLevel.RECOMMENDED, byId["shizuku_sui"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.CONDITIONAL, byId["magisk_temp_boot"]?.matchLevel)
        assertEquals("shizuku_sui", projects.first().id)
    }

    @Test
    fun evaluateProjects_nonGki419MarksKernelSuNextConditional() {
        val kernel = TempRootDiagnostics.parseKernelVersion("4.19.157-perf-g123456")
        val projects = TempRootDiagnostics.evaluateProjects(
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 31,
            bootloaderUnlocked = true,
            rootActive = false,
            shizukuReady = false,
        )

        val byId = projects.associateBy { it.id }
        assertEquals(CompatibilityMatchLevel.CONDITIONAL, byId["kernelsu_next"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.COMPATIBLE, byId["apatch"]?.matchLevel)
        assertEquals(CompatibilityMatchLevel.RECOMMENDED, byId["magisk_temp_boot"]?.matchLevel)
    }

    // -------------------------------------------------------------------------
    // buildAiAssistantPrompt & DeviceKernelReport
    // -------------------------------------------------------------------------

    @Test
    fun buildAiAssistantPrompt_includesFingerprintRepoAndVerificationInZhAndEn() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            bootloaderUnlocked = true,
            rootActive = false,
            shizukuReady = true,
        )
        val report = DeviceKernelReport(
            brand = "Google",
            model = "Pixel 8",
            device = "shiba",
            soc = "Tensor G3",
            abi = "arm64-v8a",
            androidRelease = "14",
            sdkInt = 34,
            securityPatch = "2025-02-05",
            kernel = kernel,
            verifiedBootState = "orange",
            flashLocked = "0",
            selinuxMode = "Enforcing",
            rootSnapshot = RootSandboxSnapshot(status = SandboxRuntimeStatus.STANDARD_PROOT),
            shizukuReady = true,
            suiDetected = false,
            matchedProjects = projects,
        )
        assertTrue(report.isBootloaderUnlocked)

        val lockedReport = report.copy(verifiedBootState = "green", flashLocked = "1")
        assertFalse(lockedReport.isBootloaderUnlocked)

        val ksuNext = projects.firstOrNull { it.id == "kernelsu_next" }
        assertNotNull(ksuNext)
        ksuNext!!

        val zhPrompt = TempRootDiagnostics.buildAiAssistantPrompt(report, ksuNext, isZh = true)
        assertTrue(zhPrompt.contains("6.1.75-android14-11-g1234"))
        assertTrue(zhPrompt.contains("2025-02-05"))
        assertTrue(zhPrompt.contains("https://github.com/KernelSU-Next/KernelSU-Next"))
        assertTrue(zhPrompt.contains("android-root-cli status"))
        assertTrue(zhPrompt.contains("android14-6.1"))

        val enPrompt = TempRootDiagnostics.buildAiAssistantPrompt(report, ksuNext, isZh = false)
        assertTrue(enPrompt.contains("6.1.75-android14-11-g1234"))
        assertTrue(enPrompt.contains("2025-02-05"))
        assertTrue(enPrompt.contains("https://github.com/KernelSU-Next/KernelSU-Next"))
        assertTrue(enPrompt.contains("android-root-cli status"))
        assertTrue(enPrompt.contains("android14-6.1"))
    }
}
