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
    // Kernel patch-floor window detection
    // -------------------------------------------------------------------------

    @Test
    fun detectEligibleRoutes_respectsUpstreamPatchFloors() {
        val vuln61 = TempRootDiagnostics.parseKernelVersion("6.1.162-android14-11-g1234")
        val vulnRoutes = TempRootCatalog.detectEligibleRoutes(
            kernel = vuln61,
            abi = "arm64-v8a",
            soc = "SM8650",
            securityPatch = "2026-02-01",
            bootloaderUnlocked = false,
        )
        assertTrue(TempRootRoute.DIRTY_FRAG in vulnRoutes)
        assertTrue(TempRootRoute.GHOST_LOCK in vulnRoutes)
        assertTrue(TempRootRoute.TIMER_98260 in vulnRoutes)
        assertFalse(TempRootRoute.TETHERED_FASTBOOT in vulnRoutes)
        assertFalse(TempRootRoute.ADRENO_21479 in vulnRoutes)

        // Patched past DirtyFrag (6.1.171) and GhostLock (6.1.175), still below 98260 (6.1.191)
        val mid61 = TempRootDiagnostics.parseKernelVersion("6.1.180-android14-11-g9999")
        val midRoutes = TempRootCatalog.detectEligibleRoutes(
            kernel = mid61,
            abi = "arm64-v8a",
            soc = "Tensor G3",
            securityPatch = "2026-06-05",
            bootloaderUnlocked = false,
        )
        assertFalse(TempRootRoute.DIRTY_FRAG in midRoutes)
        assertFalse(TempRootRoute.GHOST_LOCK in midRoutes)
        assertTrue(TempRootRoute.TIMER_98260 in midRoutes)

        // Fully patched above all known windows (6.12.120 >= 87 / 86 / 112)
        val patched612 = TempRootDiagnostics.parseKernelVersion("6.12.120-android16-4-gffff")
        val patchedRoutes = TempRootCatalog.detectEligibleRoutes(
            kernel = patched612,
            abi = "arm64-v8a",
            soc = "SM8750",
            securityPatch = "2026-10-05",
            bootloaderUnlocked = false,
        )
        assertTrue(patchedRoutes.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Precision per-device & per-brand project matching (NO unrelated noise)
    // -------------------------------------------------------------------------

    @Test
    fun evaluateProjects_samsungS24LockedMatchesExactS24AndSamsungLoadersOnly() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.162-android14-11-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "samsung",
            model = "SM-S921N",
            device = "e1q",
            soc = "SM8650",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 35,
            securityPatch = "2026-03-01",
            pageSizeKb = 4,
            bootloaderUnlocked = false,
            rootActive = false,
        )

        assertTrue(projects.isNotEmpty())
        assertTrue(projects.size <= 4)
        assertEquals("root_my_s24", projects.first().id)
        assertEquals(CompatibilityMatchLevel.EXACT_DEVICE, projects.first().matchLevel)

        val ids = projects.map { it.id }.toSet()
        assertTrue("dirtyfrag_samsung" in ids)
        assertTrue("root_my_galaxy_next" in ids)
        // Must NOT contain unrelated Pixel/Xiaomi/Shizuku/APatch/Magisk cards
        assertFalse(ids.any { it.contains("pixel") || it.contains("xiaomi") || it.contains("magisk") || it.contains("shizuku") })
    }

    @Test
    fun evaluateProjects_xiaomi13FuxiMatchesExactFuxiPortFirst() {
        val kernel = TempRootDiagnostics.parseKernelVersion("5.15.123-android13-8-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "Xiaomi",
            model = "2211133C",
            device = "fuxi",
            soc = "SM8550",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            securityPatch = "2025-11-01",
            bootloaderUnlocked = false,
            rootActive = false,
        )

        assertTrue(projects.isNotEmpty())
        assertEquals("fuxi_temp_root", projects.first().id)
        assertEquals(CompatibilityMatchLevel.EXACT_DEVICE, projects.first().matchLevel)
        assertFalse(projects.any { it.id.contains("samsung") || it.id.contains("pixel") || it.id.contains("vivo") })
    }

    @Test
    fun evaluateProjects_vivoX200UltraMatchesExactAndDirtyFalgVr() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.6.118-android15-8-g5678")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "vivo",
            model = "V2454A",
            device = "PD2454",
            soc = "SM8750",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 35,
            securityPatch = "2026-04-01",
            bootloaderUnlocked = false,
            rootActive = false,
        )

        assertEquals("infinitylock_x200u", projects.first().id)
        assertEquals(CompatibilityMatchLevel.EXACT_DEVICE, projects.first().matchLevel)
        assertTrue(projects.any { it.id == "dirtyfalg_vr" })
        assertFalse(projects.any { it.id.contains("samsung") || it.id.contains("pixel") })
    }

    @Test
    fun evaluateProjects_lockedBlFullyPatchedKernelReturnsEmptyList() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.12.120-android16-4-gffff")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "Google",
            model = "Pixel 9",
            device = "tokay",
            soc = "Tensor G4",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 36,
            securityPatch = "2026-11-05",
            pageSizeKb = 16,
            bootloaderUnlocked = false,
            rootActive = false,
        )

        assertTrue("Expected zero unrelated projects for fully patched locked device", projects.isEmpty())
    }

    @Test
    fun evaluateProjects_unlockedBlPatchedKernelReturnsOnlyTetheredTempBoot() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.12.120-android16-4-gffff")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "Google",
            model = "Pixel 9",
            device = "tokay",
            soc = "Tensor G4",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 36,
            securityPatch = "2026-11-05",
            pageSizeKb = 16,
            bootloaderUnlocked = true,
            rootActive = false,
        )

        assertEquals(2, projects.size)
        assertTrue(projects.all { it.matchLevel == CompatibilityMatchLevel.TETHERED_TEMP_BOOT })
        assertEquals("kernelsu_fastboot_temp_boot", projects[0].id)
        assertEquals("magisk_fastboot_temp_boot", projects[1].id)
    }

    @Test
    fun evaluateProjects_unknownBrandVulnerableGkiFallsBackToGenericGkiLoaders() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "Fairphone",
            model = "FP5",
            device = "FP5",
            soc = "QCM6490",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            securityPatch = "2026-01-05",
            bootloaderUnlocked = false,
            rootActive = false,
        )

        assertTrue(projects.isNotEmpty())
        assertTrue(projects.all { it.matchLevel == CompatibilityMatchLevel.KERNEL_GENERIC })
        assertTrue(projects.any { it.id == "dfroot" })
        assertTrue(projects.any { it.id == "ghostlock_app" })
    }

    // -------------------------------------------------------------------------
    // buildAiAssistantPrompt & buildAiSearchPrompt
    // -------------------------------------------------------------------------

    @Test
    fun buildPrompts_includeBuildIdPageSizeRepoSupportTableAndTakeoverVerification() {
        val kernel = TempRootDiagnostics.parseKernelVersion("6.1.75-android14-11-g1234")
        val routes = TempRootCatalog.detectEligibleRoutes(
            kernel = kernel,
            abi = "arm64-v8a",
            soc = "Tensor G3",
            securityPatch = "2025-02-05",
            bootloaderUnlocked = false,
        )
        val projects = TempRootDiagnostics.evaluateProjects(
            brand = "Google",
            model = "Pixel 8",
            device = "shiba",
            soc = "Tensor G3",
            kernel = kernel,
            abi = "arm64-v8a",
            sdkInt = 34,
            securityPatch = "2025-02-05",
            pageSizeKb = 16,
            bootloaderUnlocked = false,
            rootActive = false,
        )
        val report = DeviceKernelReport(
            brand = "Google",
            model = "Pixel 8",
            device = "shiba",
            soc = "Tensor G3",
            abi = "arm64-v8a",
            androidRelease = "14",
            sdkInt = 34,
            buildDisplayId = "AP2A.250205.002",
            securityPatch = "2025-02-05",
            pageSizeKb = 16,
            kernel = kernel,
            verifiedBootState = "green",
            flashLocked = "1",
            selinuxMode = "Enforcing",
            rootSnapshot = RootSandboxSnapshot(status = SandboxRuntimeStatus.STANDARD_PROOT),
            shizukuReady = true,
            suiDetected = false,
            eligibleRoutes = routes,
            matchedProjects = projects,
        )
        assertFalse(report.isBootloaderUnlocked)

        val unlockedReport = report.copy(verifiedBootState = "orange", flashLocked = "0")
        assertTrue(unlockedReport.isBootloaderUnlocked)

        val timerRoot = projects.firstOrNull { it.id == "timerroot_pixel" }
        assertNotNull(timerRoot)
        timerRoot!!

        val zhPrompt = TempRootDiagnostics.buildAiAssistantPrompt(report, timerRoot, isZh = true)
        assertTrue(zhPrompt.contains("6.1.75-android14-11-g1234"))
        assertTrue(zhPrompt.contains("AP2A.250205.002"))
        assertTrue(zhPrompt.contains("16 KB"))
        assertTrue(zhPrompt.contains("https://github.com/MVN123123123123123/TimerRoot"))
        assertTrue(zhPrompt.contains("supported-devices.md"))
        assertTrue(zhPrompt.contains("android-root-cli status"))

        val enPrompt = TempRootDiagnostics.buildAiAssistantPrompt(report, timerRoot, isZh = false)
        assertTrue(enPrompt.contains("6.1.75-android14-11-g1234"))
        assertTrue(enPrompt.contains("AP2A.250205.002"))
        assertTrue(enPrompt.contains("16 KB"))
        assertTrue(enPrompt.contains("https://github.com/MVN123123123123123/TimerRoot"))
        assertTrue(enPrompt.contains("android-root-cli status"))

        val searchZh = TempRootDiagnostics.buildAiSearchPrompt(report, isZh = true)
        assertTrue(searchZh.contains(TempRootDiagnostics.UPSTREAM_TRACKER_URL))
        assertTrue(searchZh.contains("AP2A.250205.002"))

        val searchEn = TempRootDiagnostics.buildAiSearchPrompt(report, isZh = false)
        assertTrue(searchEn.contains(TempRootDiagnostics.UPSTREAM_TRACKER_URL))
        assertTrue(searchEn.contains("AP2A.250205.002"))
    }
}
