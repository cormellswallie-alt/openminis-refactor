package com.openminis.app.sandbox.root

/**
 * Underlying temporary-root mechanism / compatibility window inferred from kernel version,
 * SoC, security patch date, and Bootloader state.
 */
enum class TempRootRoute(
    val shortLabel: String,
) {
    DIRTY_FRAG("DirtyFrag · CVE-2026-43284"),
    GHOST_LOCK("GhostLock · CVE-2026-43499"),
    TIMER_98260("Timer UAF · CVE-2026-98260"),
    ADRENO_21479("Adreno GPU · CVE-2025-21479"),
    TETHERED_FASTBOOT("Fastboot RAM Boot"),
}

/**
 * Normalized device identity used for strict brand / model / codename matching.
 */
internal data class DeviceMatchContext(
    val brandLower: String,
    val modelLower: String,
    val deviceLower: String,
    val socLower: String,
    val combinedIdentity: String,
    val abi: String,
    val isArm64: Boolean,
    val sdkInt: Int,
    val securityPatch: String,
    val kernel: KernelVersionInfo,
    val pageSizeKb: Int,
    val bootloaderUnlocked: Boolean,
    val rootActive: Boolean,
    val routes: Set<TempRootRoute>,
) {
    fun matchesAnyToken(vararg tokens: String): Boolean =
        tokens.any { token -> combinedIdentity.contains(token, ignoreCase = true) }

    fun matchesBrand(vararg brands: String): Boolean =
        brands.any { b ->
            brandLower.contains(b, ignoreCase = true) ||
                modelLower.contains(b, ignoreCase = true)
        }
}

/**
 * Curated catalog of real open-source temporary-root projects with strict per-device,
 * per-brand, and per-kernel-window matching rules.
 *
 * Unlike generic root directories, only projects whose concrete prerequisites match
 * the measured device are emitted — eliminating unrelated permanent-root or mismatched cards.
 */
internal object TempRootCatalog {

    private const val MAX_MATCHED_PROJECTS = 4

    /** Upstream patch floors (first fixed stable kernel patch per major.minor). */
    private val DIRTY_FRAG_FIXED_PATCH = mapOf(
        510 to 255,
        515 to 205,
        601 to 171,
        606 to 138,
        612 to 87,
        618 to 28,
        700 to 5,
    )

    private val GHOST_LOCK_FIXED_PATCH = mapOf(
        510 to 261,
        515 to 212,
        601 to 175,
        606 to 140,
        612 to 86,
        618 to 27,
        700 to 4,
    )

    private val TIMER_98260_FIXED_PATCH = mapOf(
        601 to 191,
        606 to 158,
        612 to 112,
        618 to 54,
        702 to 8,
    )

    /**
     * Infer which temporary-root compatibility windows apply to the observed kernel / SoC / BL.
     * Note: Vendors may backport fixes without bumping `uname -r`, so results are candidates
     * that must still be verified against each project's live upstream support table.
     */
    fun detectEligibleRoutes(
        kernel: KernelVersionInfo,
        abi: String,
        soc: String,
        securityPatch: String,
        bootloaderUnlocked: Boolean,
    ): Set<TempRootRoute> {
        val routes = linkedSetOf<TempRootRoute>()
        val isArm64 = abi.contains("arm64", ignoreCase = true) ||
            abi.contains("aarch64", ignoreCase = true)
        val kv = kernel.majorMinorCode

        if (bootloaderUnlocked) {
            routes += TempRootRoute.TETHERED_FASTBOOT
        }

        if (!isArm64 || kernel.major <= 0) {
            return routes
        }

        // DirtyFrag (CVE-2026-43284): GKI 5.10–7.0 below upstream fixed patch floor
        val dfFixed = DIRTY_FRAG_FIXED_PATCH[kv]
        if (kernel.isGki && dfFixed != null && kernel.patch < dfFixed) {
            routes += TempRootRoute.DIRTY_FRAG
        }

        // GhostLock (CVE-2026-43499): ARM64 4.4–5.4 legacy targets or 5.10–7.0 below patch floor
        val glFixed = GHOST_LOCK_FIXED_PATCH[kv]
        if (kv in 404..504 || (glFixed != null && kernel.patch < glFixed)) {
            routes += TempRootRoute.GHOST_LOCK
        }

        // POSIX CPU timer UAF (CVE-2026-98260): ARM64 5.10/5.15 selected builds or 6.1–7.2 below patch floor
        val timerFixed = TIMER_98260_FIXED_PATCH[kv]
        if (kv == 510 || kv == 515 || (timerFixed != null && kernel.patch < timerFixed)) {
            routes += TempRootRoute.TIMER_98260
        }

        // Adreno GPU (CVE-2025-21479): Qualcomm Snapdragon/Adreno before 2025-06-05 patch
        val isQualcomm = soc.contains("qcom", ignoreCase = true) ||
            soc.contains("snapdragon", ignoreCase = true) ||
            soc.contains("sm8", ignoreCase = true) ||
            soc.contains("sm7", ignoreCase = true) ||
            soc.contains("kalama", ignoreCase = true) ||
            soc.contains("pineapple", ignoreCase = true) ||
            soc.contains("taro", ignoreCase = true) ||
            soc.contains("lahaina", ignoreCase = true) ||
            soc.contains("waipio", ignoreCase = true)
        if (isQualcomm && kv in 510..606 && isSecurityPatchBefore(securityPatch, "2025-06-05")) {
            routes += TempRootRoute.ADRENO_21479
        }

        return routes
    }

    internal fun isSecurityPatchBefore(securityPatch: String, cutoffIso: String): Boolean {
        val clean = securityPatch.trim()
        if (clean.length < 10 || clean[4] != '-' || clean[7] != '-') return false
        return clean.substring(0, 10) < cutoffIso
    }

    /**
     * Return strictly matched temporary-root projects ranked from most specific
     * ([CompatibilityMatchLevel.EXACT_DEVICE]) to fallback ([CompatibilityMatchLevel.KERNEL_GENERIC]),
     * capped at [MAX_MATCHED_PROJECTS]. Returns empty list if nothing matches.
     */
    fun matchProjects(ctx: DeviceMatchContext): List<RootEcosystemProject> {
        val matched = mutableListOf<RootEcosystemProject>()
        val kv = ctx.kernel.majorMinorCode
        val kVer = formatKernelShort(ctx.kernel)

        val hasDirtyFrag = TempRootRoute.DIRTY_FRAG in ctx.routes
        val hasGhostLock = TempRootRoute.GHOST_LOCK in ctx.routes
        val hasTimer = TempRootRoute.TIMER_98260 in ctx.routes
        val hasAdreno = TempRootRoute.ADRENO_21479 in ctx.routes

        // =====================================================================
        // Tier 1: Exact Device / Codename Matches (highest precision)
        // =====================================================================
        collectExactDeviceMatches(ctx, kv, kVer, hasDirtyFrag, hasGhostLock, hasTimer, hasAdreno, matched)

        // =====================================================================
        // Tier 2: Brand + Kernel Window Matches
        // =====================================================================
        collectBrandKernelMatches(ctx, kv, kVer, hasDirtyFrag, hasGhostLock, hasTimer, matched)

        // =====================================================================
        // Tier 3: Unlocked Bootloader Tethered RAM Temp-Boot (ONLY if BL unlocked)
        // =====================================================================
        if (ctx.bootloaderUnlocked) {
            if (ctx.isArm64 && ctx.kernel.isGki && kv >= 510) {
                matched += RootEcosystemProject(
                    id = "kernelsu_fastboot_temp_boot",
                    name = "KernelSU (fastboot boot LKM 临时引导)",
                    category = ProjectCategory.TETHERED_TEMP_BOOT,
                    matchLevel = CompatibilityMatchLevel.TETHERED_TEMP_BOOT,
                    routeLabel = TempRootRoute.TETHERED_FASTBOOT.shortLabel,
                    transportLabelZh = "BL 已解锁 · fastboot boot（重启即还原）",
                    transportLabelEn = "Unlocked BL · fastboot boot (reboot clears)",
                    repoUrl = "https://github.com/tiann/KernelSU",
                    supportTableUrl = "https://kernelsu.org/guide/installation.html",
                    summaryZh = "利用已解锁 Bootloader 通过 `fastboot boot` 从内存临时引导 KMI 匹配的 KernelSU LKM 镜像，不改写原厂分区。",
                    summaryEn = "Boots a KMI-matched KernelSU LKM image in RAM via `fastboot boot` without flashing partitions.",
                    reasonZh = "检测到 Bootloader 已解锁且为 ARM64 GKI 内核 ($kVer)，支持官方 KMI 内存临时引导，重启后恢复原厂。",
                    reasonEn = "Unlocked Bootloader with ARM64 GKI kernel ($kVer) supports RAM-only `fastboot boot` temp root.",
                )
            }
            matched += RootEcosystemProject(
                id = "magisk_fastboot_temp_boot",
                name = "Magisk (fastboot boot 内存临时引导)",
                category = ProjectCategory.TETHERED_TEMP_BOOT,
                matchLevel = CompatibilityMatchLevel.TETHERED_TEMP_BOOT,
                routeLabel = TempRootRoute.TETHERED_FASTBOOT.shortLabel,
                transportLabelZh = "BL 已解锁 · fastboot boot（不刷写分区）",
                transportLabelEn = "Unlocked BL · fastboot boot (non-persistent)",
                repoUrl = "https://github.com/topjohnwu/Magisk",
                supportTableUrl = "https://topjohnwu.github.io/Magisk/install.html",
                summaryZh = "通过 `fastboot boot magisk_patched.img` 临时内存引导获得 Root，不写入 boot/init_boot，重启即失效。",
                summaryEn = "Temporary RAM boot via `fastboot boot magisk_patched.img`; leaves partitions untouched and clears on reboot.",
                reasonZh = "检测到 Bootloader 已解锁，适用所有 Android 设备的无刷机 `fastboot boot` 临时 Root 方案。",
                reasonEn = "Unlocked Bootloader detected; supports partition-safe tethered `fastboot boot` temp root.",
            )
        }

        // =====================================================================
        // Tier 4: Generic GKI / Multi-Brand Kernel Fallback
        // Only added when no exact-device hit and < 2 brand-specific hits exist.
        // =====================================================================
        val brandOrExactCount = matched.count {
            it.matchLevel == CompatibilityMatchLevel.EXACT_DEVICE ||
                it.matchLevel == CompatibilityMatchLevel.BRAND_KERNEL
        }
        if (brandOrExactCount < 2) {
            if (hasDirtyFrag) {
                matched += RootEcosystemProject(
                    id = "dfroot",
                    name = "DFRoot",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.KERNEL_GENERIC,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端运行 · 免 Shizuku · 重启失效",
                    transportLabelEn = "On-device · No Shizuku · Clears on reboot",
                    repoUrl = "https://github.com/diabl0w/DFRoot",
                    supportTableUrl = "https://github.com/diabl0w/DFRoot#readme",
                    summaryZh = "通用 GKI DirtyFrag 设备端临时 Root 加载器，支持动态 late-load 多种 KernelSU 管理器。",
                    summaryEn = "Broad manager-agnostic on-device DirtyFrag loader for GKI devices with KernelSU late-load.",
                    reasonZh = "检测到 GKI 内核 $kVer 低于 DirtyFrag 上游修复补丁线，可作为通用 GKI 候选方案核对。",
                    reasonEn = "GKI kernel $kVer is below the DirtyFrag upstream fix floor; candidate generic GKI loader.",
                )
            }
            if (hasGhostLock) {
                matched += RootEcosystemProject(
                    id = "ghostlock_app",
                    name = "GhostLock App",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.KERNEL_GENERIC,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "设备端 / Shizuku · 按 uname -r 匹配",
                    transportLabelEn = "On-device / Shizuku · uname -r profiles",
                    repoUrl = "https://github.com/YuKongA/ghostlock-app",
                    supportTableUrl = "https://github.com/YuKongA/ghostlock-app/blob/main/docs/kernel_profiles/SUPPORTED_DEVICES.md",
                    summaryZh = "多品牌 `uname -r` 内核配置库驱动的 GhostLock 临时 Root 应用，支持核对/导入精确内核 Profile。",
                    summaryEn = "Multi-brand GhostLock app with exact `uname -r` kernel profiles and KernelSU late-load.",
                    reasonZh = "内核 $kVer 位于 GhostLock 窗口内，可在其 `SUPPORTED_DEVICES.md` 中核对本机完整 `uname -r`。",
                    reasonEn = "Kernel $kVer is within the GhostLock window; verify exact `uname -r` in `SUPPORTED_DEVICES.md`.",
                )
            }
            if (hasTimer) {
                matched += RootEcosystemProject(
                    id = "ksulateload",
                    name = "KsuLateLoad",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.KERNEL_GENERIC,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "需 Shizuku · 一键 late-load KernelSU",
                    transportLabelEn = "Requires Shizuku · KernelSU late-load",
                    repoUrl = "https://github.com/NanoTurtle1145/KsuLateLoad",
                    supportTableUrl = "https://github.com/NanoTurtle1145/KsuLateLoad#readme",
                    summaryZh = "基于 Shizuku 与 CVE-2026-98260 的 KernelSU 延迟加载（late-load）临时 Root 辅助工具。",
                    summaryEn = "Shizuku-based CVE-2026-98260 KernelSU late-load temporary root helper.",
                    reasonZh = "内核 $kVer 低于 CVE-2026-98260 上游修复补丁线，可核对是否支持本机偏移与 KMI。",
                    reasonEn = "Kernel $kVer is below the CVE-2026-98260 upstream fix floor; verify device offset support.",
                )
            }
        }

        // Deduplicate by ID, prioritize highest match tier, and cap to avoid card clutter.
        return matched
            .distinctBy { it.id }
            .sortedBy { it.matchLevel.ordinal }
            .take(MAX_MATCHED_PROJECTS)
    }

    private fun collectExactDeviceMatches(
        ctx: DeviceMatchContext,
        kv: Int,
        kVer: String,
        hasDirtyFrag: Boolean,
        hasGhostLock: Boolean,
        hasTimer: Boolean,
        hasAdreno: Boolean,
        out: MutableList<RootEcosystemProject>,
    ) {
        val anyLockedRoute = hasDirtyFrag || hasGhostLock || hasTimer

        // --- Samsung exact models ---
        if (ctx.matchesBrand("samsung")) {
            if ((hasDirtyFrag || hasGhostLock) && ctx.matchesAnyToken("sm-s948", "m3q", "s26 ultra")) {
                out += RootEcosystemProject(
                    id = "root_my_galaxy_ultra",
                    name = "Root My Galaxy Ultra",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "GhostLock + DirtyFrag",
                    transportLabelZh = "设备端 / Shizuku · S26 Ultra 专版",
                    transportLabelEn = "On-device / Shizuku · S26 Ultra",
                    repoUrl = "https://github.com/xorpix/Root-My-Galaxy-Ultra",
                    supportTableUrl = "https://github.com/xorpix/Root-My-Galaxy-Ultra/blob/main/docs/S26-ULTRA-SUPPORT.md",
                    summaryZh = "专为 Galaxy S26 Ultra (`m3q`) 打造的临时 Root 加载器，支持 KernelSU / Next / BakaSU / KowSU。",
                    summaryEn = "Dedicated Galaxy S26 Ultra (`m3q`) temporary root loader with multi-manager late-load.",
                    reasonZh = "精确命中 Galaxy S26 Ultra 机型且内核 $kVer 位于 GhostLock/DirtyFrag 兼容窗口。",
                    reasonEn = "Exact Galaxy S26 Ultra model match with kernel $kVer inside GhostLock/DirtyFrag window.",
                )
            }
            if ((hasGhostLock || hasTimer) && ctx.matchesAnyToken("sm-s931", "sm-s936", "sm-s937", "sm-s938", "pa1q", "pa2q", "pa3q", "s25")) {
                out += RootEcosystemProject(
                    id = "root_my_galaxy_extended",
                    name = "Root My Galaxy Extended",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "GhostLock + CVE-2026-98260",
                    transportLabelZh = "设备端 / Shizuku · S25 系列专版",
                    transportLabelEn = "On-device / Shizuku · S25 series",
                    repoUrl = "https://github.com/igorcv88/Root-My-Galaxy-Extended",
                    supportTableUrl = "https://github.com/igorcv88/Root-My-Galaxy-Extended#supported-devices",
                    summaryZh = "针对 Galaxy S25 系列适配的临时 Root 工具，支持 GhostLock 与 CVE-2026-98260 通道。",
                    summaryEn = "Galaxy S25 series temporary root loader supporting GhostLock and CVE-2026-98260.",
                    reasonZh = "精确命中 Galaxy S25 系列型号且内核 $kVer 符合兼容窗口，需核对具体固件版本号。",
                    reasonEn = "Exact Galaxy S25 series match with kernel $kVer in window; verify exact build ID.",
                )
            }
            if ((hasGhostLock || hasTimer) && ctx.matchesAnyToken("sm-s921", "sm-s926", "sm-s928", "sm-f741", "sm-f956", "e1q", "e2q", "e3q", "s24", "fold6", "flip6")) {
                out += RootEcosystemProject(
                    id = "root_my_s24",
                    name = "RootMyS24",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "GhostLock + CVE-2026-98260",
                    transportLabelZh = "Shizuku / ADB · S24 / Fold6 / Flip6 专版",
                    transportLabelEn = "Shizuku / ADB · S24 / Fold6 / Flip6",
                    repoUrl = "https://github.com/NanoTurtle1145/root-my-s24",
                    supportTableUrl = "https://github.com/NanoTurtle1145/root-my-s24#%E6%94%AF%E6%8C%81%E8%AE%BE%E5%A4%87",
                    summaryZh = "针对 Galaxy S24 / S24 Ultra、Z Flip6、国行 Z Fold6 定制的临时 Root 方案。",
                    summaryEn = "Tailored temporary root loader for Galaxy S24/S24 Ultra, Z Flip6, and CN Z Fold6 builds.",
                    reasonZh = "精确命中 Samsung S24 / Z6 系列型号且内核 $kVer 处于支持区间，请核对仓库已验证固件列表。",
                    reasonEn = "Exact Galaxy S24/Z6 match with kernel $kVer in range; cross-check verified firmware list.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("sm-f956", "q6q", "fold6")) {
                out += RootEcosystemProject(
                    id = "ghostlock_galaxy_fold6",
                    name = "GhostLock-Galaxy (Z Fold6)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "ADB / Shizuku · Z Fold6 专版",
                    transportLabelEn = "ADB / Shizuku · Z Fold6",
                    repoUrl = "https://github.com/wxxsfxyzm/GhostLock-Galaxy",
                    supportTableUrl = "https://github.com/wxxsfxyzm/GhostLock-Galaxy#registered-kernel-profiles",
                    summaryZh = "面向 Galaxy Z Fold6 (`SM-F9560`) 的 GhostLock 临时 Root 与内核配置库。",
                    summaryEn = "GhostLock temporary root and kernel profile set for Galaxy Z Fold6 (`SM-F9560`).",
                    reasonZh = "精确命中 Galaxy Z Fold6 且内核 $kVer 位于 GhostLock 兼容窗口。",
                    reasonEn = "Exact Galaxy Z Fold6 match with kernel $kVer in GhostLock window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("sm-s911", "dm1q", "s23")) {
                out += RootEcosystemProject(
                    id = "root_my_s23",
                    name = "root-my-s23",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "设备端免电脑 · S23 专版",
                    transportLabelEn = "On-device (no PC) · S23",
                    repoUrl = "https://github.com/zxsos/root-my-s23",
                    supportTableUrl = "https://github.com/zxsos/root-my-s23#readme",
                    summaryZh = "专为 Galaxy S23 (`SM-S9110`) 打造的免电脑开机重装临时 KernelSU late-load 方案。",
                    summaryEn = "PC-less GhostLock + KernelSU late-load temp root tailored for Galaxy S23 (`SM-S9110`).",
                    reasonZh = "精确命中 Galaxy S23 且内核 $kVer 处于 GhostLock 区间。",
                    reasonEn = "Exact Galaxy S23 match with kernel $kVer inside GhostLock window.",
                )
            }
            if ((hasDirtyFrag || hasGhostLock) && ctx.matchesAnyToken("sm-s901", "sm-s906", "sm-s908", "sm-s948", "fold8", "s22", "s26")) {
                out += RootEcosystemProject(
                    id = "ghostsam",
                    name = "GhostSam",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "DirtyFrag + GhostLock",
                    transportLabelZh = "PC ADB · S22 / S26 / Fold8",
                    transportLabelEn = "PC ADB · S22 / S26 / Fold8",
                    repoUrl = "https://github.com/snothin/GhostSam",
                    supportTableUrl = "https://github.com/snothin/GhostSam#supported-devices",
                    summaryZh = "支持 Galaxy S22、S26 与 Z Fold8 的 DirtyFrag / GhostLock 临时 Root 工具套件。",
                    summaryEn = "DirtyFrag & GhostLock temporary root toolkit targeting Galaxy S22, S26, and Z Fold8.",
                    reasonZh = "命中 GhostSam 支持机型列表且内核 $kVer 处于对应 KMI 窗口。",
                    reasonEn = "Matches GhostSam target device list with kernel $kVer in eligible KMI window.",
                )
            }
        }

        // --- Google Pixel exact Android 17 / Pixel 10 match ---
        if (ctx.matchesBrand("google", "pixel")) {
            if (hasDirtyFrag && ctx.sdkInt >= 37 &&
                TempRootCatalog.isSecurityPatchBefore(ctx.securityPatch, "2026-09-01")
            ) {
                out += RootEcosystemProject(
                    id = "lspromise",
                    name = "LSPromise",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "CVE-2026-49881 + DirtyFrag",
                    transportLabelZh = "设备端免 Shizuku · Android 17 Pixel",
                    transportLabelEn = "On-device · No Shizuku · Android 17 Pixel",
                    repoUrl = "https://github.com/LSPosed/LSPromise",
                    supportTableUrl = "https://github.com/LSPosed/LSPromise#readme",
                    summaryZh = "面向 Android 17（补丁早于 2026-09-01）的免 Shizuku 一键 KernelSU 临时 Root 链。",
                    summaryEn = "Shizuku-free Android 17 (pre-2026-09-01 SPL) temporary KernelSU chain.",
                    reasonZh = "检测到 Pixel Android 17 (API ${ctx.sdkInt}) 且安全补丁 ${ctx.securityPatch} 早于 2026-09-01，内核 $kVer 命中。",
                    reasonEn = "Pixel Android 17 (API ${ctx.sdkInt}) with SPL ${ctx.securityPatch} before 2026-09-01 and kernel $kVer.",
                )
            }
        }

        // --- Xiaomi / Redmi / POCO exact models ---
        if (ctx.matchesBrand("xiaomi", "redmi", "poco")) {
            if (hasGhostLock && ctx.matchesAnyToken("fuxi", "2211133")) {
                out += RootEcosystemProject(
                    id = "fuxi_temp_root",
                    name = "fuxi-temp-root (Xiaomi 13)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Xiaomi 13 (fuxi) 专版 · 重启失效",
                    transportLabelEn = "Xiaomi 13 (fuxi) · Clears on reboot",
                    repoUrl = "https://github.com/realskyrin/fuxi-temp-root",
                    supportTableUrl = "https://github.com/realskyrin/fuxi-temp-root#readme",
                    summaryZh = "针对小米 13 (`fuxi`) 定制的临时 Root 方案，支持 KernelSU late-load 越狱模式。",
                    summaryEn = "Dedicated Xiaomi 13 (`fuxi`) temporary root with KernelSU late-load.",
                    reasonZh = "精确命中设备代号 `fuxi` (Xiaomi 13) 且内核 $kVer 位于兼容区间。",
                    reasonEn = "Exact device codename `fuxi` (Xiaomi 13) match with compatible kernel $kVer.",
                )
            }
            if (ctx.matchesAnyToken("manet", "23117rk66")) {
                out += RootEcosystemProject(
                    id = "redmi_k70_pro_temp_root",
                    name = "redmik70pro (Redmi K70 Pro)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = "MIUI / HyperOS Temp Root",
                    transportLabelZh = "PC ADB · Redmi K70 Pro (manet) 专版",
                    transportLabelEn = "PC ADB · Redmi K70 Pro (manet)",
                    repoUrl = "https://github.com/Berge520/redmik70pro",
                    supportTableUrl = "https://github.com/Berge520/redmik70pro#readme",
                    summaryZh = "专为 Redmi K70 Pro (`manet`, HyperOS 3 / Android 16) 打造的临时 Root 工具。",
                    summaryEn = "Dedicated temporary root toolkit for Redmi K70 Pro (`manet`, HyperOS 3).",
                    reasonZh = "精确命中 Redmi K70 Pro (`manet`) 机型。",
                    reasonEn = "Exact Redmi K70 Pro (`manet`) model match.",
                )
            }
            if (hasTimer && kv == 612 && ctx.matchesAnyToken("popsicle")) {
                out += RootEcosystemProject(
                    id = "xiaomi17_promax_98260",
                    name = "CVE-2026-98260-Xiaomi-17-Pro-Max",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Xiaomi 17 Pro Max (popsicle) 专版",
                    transportLabelEn = "Xiaomi 17 Pro Max (popsicle)",
                    repoUrl = "https://github.com/starriv/CVE-2026-98260-Xiaomi-17-Pro-Max",
                    supportTableUrl = "https://github.com/starriv/CVE-2026-98260-Xiaomi-17-Pro-Max#readme",
                    summaryZh = "针对 Xiaomi 17 Pro Max (`popsicle`, 6.12 内核, HyperOS OS4.0) 适配的 98260 临时 Root。",
                    summaryEn = "CVE-2026-98260 port for Xiaomi 17 Pro Max (`popsicle`, 6.12 kernel, HyperOS OS4.0).",
                    reasonZh = "精确命中 `popsicle` 且内核 $kVer 属于 6.12 兼容窗口。",
                    reasonEn = "Exact `popsicle` codename match with 6.12 kernel $kVer.",
                )
            }
            if (ctx.matchesAnyToken("violin", "jinghu", "dijun", "xring")) {
                if (hasTimer && kv == 618) {
                    out += RootEcosystemProject(
                        id = "xring_98260_os4",
                        name = "xring-CVE-2026-98260-OS4.0",
                        category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                        matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                        routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                        transportLabelZh = "XRING O1 (6.18) 专版",
                        transportLabelEn = "XRING O1 (6.18)",
                        repoUrl = "https://github.com/ChaYeWuu/xring-CVE-2026-98260-OS4.0",
                        supportTableUrl = "https://github.com/ChaYeWuu/xring-CVE-2026-98260-OS4.0#readme",
                        summaryZh = "专为小米玄戒 XRING O1 (`violin`/`jinghu`/`dijun`, 6.18 内核) 定制的临时 Root。",
                        summaryEn = "Dedicated XRING O1 (`violin`/`jinghu`/`dijun`, 6.18) CVE-2026-98260 temp root.",
                        reasonZh = "精确命中 XRING O1 设备且内核 $kVer 为 6.18 分支。",
                        reasonEn = "Exact XRING O1 device match on 6.18 kernel ($kVer).",
                    )
                } else if (hasGhostLock && kv == 606) {
                    out += RootEcosystemProject(
                        id = "ghostlock_xringo1",
                        name = "ghostlock-xringo1",
                        category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                        matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                        routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                        transportLabelZh = "XRING O1 (6.6) 专版",
                        transportLabelEn = "XRING O1 (6.6)",
                        repoUrl = "https://github.com/ayyy7128/ghostlock-xringo1",
                        supportTableUrl = "https://github.com/ayyy7128/ghostlock-xringo1#readme",
                        summaryZh = "针对小米玄戒 XRING O1 (6.6.77 / 6.6.118) 的 GhostLock 临时 Root 适配。",
                        summaryEn = "GhostLock temp-root port for XRING O1 on 6.6.77 and 6.6.118 kernels.",
                        reasonZh = "精确命中 XRING O1 且内核 $kVer 处于 6.6 区间。",
                        reasonEn = "Exact XRING O1 match on 6.6 kernel ($kVer).",
                    )
                }
            }
            if (anyLockedRoute && ctx.matchesAnyToken("rubens", "matisse", "22041211", "22021211")) {
                out += RootEcosystemProject(
                    id = "redmi_k50_temp_root",
                    name = "redmi-k50-temp-root",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Redmi K50 专版",
                    transportLabelEn = "Redmi K50 specific",
                    repoUrl = "https://github.com/noctide/redmi-k50-temp-root",
                    supportTableUrl = "https://github.com/noctide/redmi-k50-temp-root#readme",
                    summaryZh = "面向 Redmi K50 系列的临时 Root 适配仓库。",
                    summaryEn = "Device-specific temporary root port for Redmi K50 series.",
                    reasonZh = "精确命中 Redmi K50 机型与兼容内核 $kVer。",
                    reasonEn = "Exact Redmi K50 device match with compatible kernel $kVer.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("emerald")) {
                out += RootEcosystemProject(
                    id = "ghostlock_emerald",
                    name = "ghostlock-emerald (POCO M6 Pro 4G)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "POCO M6 Pro 4G (emerald) 专版",
                    transportLabelEn = "POCO M6 Pro 4G (emerald)",
                    repoUrl = "https://github.com/datfooldive/ghostlock-emerald",
                    supportTableUrl = "https://github.com/datfooldive/ghostlock-emerald#readme",
                    summaryZh = "面向 POCO M6 Pro 4G (`emerald`) 的 GhostLock 临时 Root 适配。",
                    summaryEn = "GhostLock temporary root port for POCO M6 Pro 4G (`emerald`).",
                    reasonZh = "精确命中设备代号 `emerald` 且内核 $kVer 处于 GhostLock 区间。",
                    reasonEn = "Exact `emerald` codename match with kernel $kVer in GhostLock window.",
                )
            }
        }

        // --- vivo / iQOO exact models ---
        if (ctx.matchesBrand("vivo", "iqoo")) {
            if (hasTimer && ctx.matchesAnyToken("v2454", "pd2454", "x200 ultra")) {
                out += RootEcosystemProject(
                    id = "infinitylock_x200u",
                    name = "infinitylock-app (vivo X200 Ultra)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Shizuku · vivo X200 Ultra 专版",
                    transportLabelEn = "Shizuku · vivo X200 Ultra",
                    repoUrl = "https://github.com/kailashrs/infinitylock-app",
                    supportTableUrl = "https://github.com/kailashrs/infinitylock-app#readme",
                    summaryZh = "专为 vivo X200 Ultra (`V2454A`/`PD2454`) 设计的固件+内核配对 Shizuku 临时 Root 启动器。",
                    summaryEn = "Firmware+kernel paired Shizuku temporary root launcher for vivo X200 Ultra (`PD2454`).",
                    reasonZh = "精确命中 vivo X200 Ultra (`PD2454`) 且内核 $kVer 位于 98260 窗口。",
                    reasonEn = "Exact vivo X200 Ultra (`PD2454`) match with kernel $kVer in 98260 window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("pd2415", "v2415", "x200")) {
                out += RootEcosystemProject(
                    id = "ghostlock_x200",
                    name = "GhostLock-X200 (vivo X200)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "PC / 伴侣 App · vivo X200 专版",
                    transportLabelEn = "PC / Companion App · vivo X200",
                    repoUrl = "https://github.com/xiaohj233/ghostlock-x200-root",
                    supportTableUrl = "https://github.com/xiaohj233/ghostlock-x200-root#readme",
                    summaryZh = "针对 vivo X200 (`PD2415`) 的 GhostLock 临时 Root 方案。",
                    summaryEn = "GhostLock temporary root tailored for vivo X200 (`PD2415`).",
                    reasonZh = "精确命中 vivo X200 (`PD2415`) 且内核 $kVer 位于 GhostLock 窗口。",
                    reasonEn = "Exact vivo X200 (`PD2415`) match with kernel $kVer in GhostLock window.",
                )
            }
            if (hasAdreno && kv == 510 && ctx.matchesAnyToken("v2272", "neo8", "neo 8")) {
                out += RootEcosystemProject(
                    id = "adreno_iqoo_neo8",
                    name = "cve-2025-21479_iqooneo8",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.ADRENO_21479.shortLabel,
                    transportLabelZh = "PC ADB · iQOO Neo8 (5.10) 专版",
                    transportLabelEn = "PC ADB · iQOO Neo8 (5.10)",
                    repoUrl = "https://github.com/Qingizi7/cve-2025-21479_iqooneo8",
                    supportTableUrl = "https://github.com/Qingizi7/cve-2025-21479_iqooneo8#readme",
                    summaryZh = "针对 iQOO Neo8 (`SM8475`, 5.10 内核, 2025-06 前 GPU 驱动) 的 Adreno 临时 Root。",
                    summaryEn = "Adreno GPU temporary root port for iQOO Neo8 (`SM8475`, 5.10, pre-Jun-2025 GPU).",
                    reasonZh = "精确命中 iQOO Neo8、5.10 内核与 2025-06 前补丁窗口。",
                    reasonEn = "Exact iQOO Neo8 + 5.10 kernel + pre-Jun-2025 SPL match.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("i2302", "v2334", "iqoo z9", "vivo t3")) {
                out += RootEcosystemProject(
                    id = "iqoo_z9_vivo_t3_ghostlock",
                    name = "iQOO Z9 / vivo T3 GhostLock",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "iQOO Z9 5G / vivo T3 5G 专版",
                    transportLabelEn = "iQOO Z9 5G / vivo T3 5G",
                    repoUrl = "https://github.com/ankitrawatgit/iQOO-Z9_5G-vivo-T3_5G-Root-GhostLock",
                    supportTableUrl = "https://github.com/ankitrawatgit/iQOO-Z9_5G-vivo-T3_5G-Root-GhostLock#readme",
                    summaryZh = "面向 iQOO Z9 5G 与 vivo T3 5G 的 GhostLock 临时 Root 适配。",
                    summaryEn = "GhostLock temporary root port for iQOO Z9 5G and vivo T3 5G.",
                    reasonZh = "精确命中 iQOO Z9 / vivo T3 机型与 GhostLock 兼容内核 $kVer。",
                    reasonEn = "Exact iQOO Z9 / vivo T3 match with kernel $kVer in GhostLock window.",
                )
            }
        }

        // --- OnePlus / OPPO / Realme exact models ---
        if (ctx.matchesBrand("oneplus", "oppo", "realme")) {
            if (hasTimer && kv == 618 && ctx.matchesAnyToken("pyb110")) {
                out += RootEcosystemProject(
                    id = "oneplus16_pyb110",
                    name = "OnePlus 16 (PYB110) Temp-Root Kit",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "OnePlus 16 (PYB110, 6.18) 专版",
                    transportLabelEn = "OnePlus 16 (PYB110, 6.18)",
                    repoUrl = "https://github.com/AzirX1337/CVE-2026-98260-OnePlus16-PYB110-Jailbreak",
                    supportTableUrl = "https://github.com/AzirX1337/CVE-2026-98260-OnePlus16-PYB110-Jailbreak#readme",
                    summaryZh = "专为 OnePlus 16 (`PYB110`, 6.18 ColorOS 17) 打造的 KernelSU / FinaSU 临时 Root。",
                    summaryEn = "Dedicated CVE-2026-98260 temp root kit for OnePlus 16 (`PYB110`, 6.18).",
                    reasonZh = "精确命中 OnePlus 16 (`PYB110`) 与 6.18 内核 ($kVer)。",
                    reasonEn = "Exact OnePlus 16 (`PYB110`) and 6.18 kernel ($kVer) match.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("plk110", "ace 6t", "oneplus 15")) {
                out += RootEcosystemProject(
                    id = "ghostlock_for_oneplus_plk110",
                    name = "GhostLock-for-OnePlus (Ace 6T / 15)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "PC ADB · Ace 6T / OnePlus 15 专版",
                    transportLabelEn = "PC ADB · Ace 6T / OnePlus 15",
                    repoUrl = "https://github.com/p2p3p/GhostLock-for-OnePlus",
                    supportTableUrl = "https://github.com/p2p3p/GhostLock-for-OnePlus#readme",
                    summaryZh = "针对一加 Ace 6T 与 OnePlus 15 (`PLK110`) 适配的 GhostLock 临时 Root。",
                    summaryEn = "GhostLock temporary root port for OnePlus Ace 6T and OnePlus 15 (`PLK110`).",
                    reasonZh = "精确命中 OnePlus Ace 6T / 15 (`PLK110`) 且内核 $kVer 位于兼容窗口。",
                    reasonEn = "Exact OnePlus Ace 6T / 15 (`PLK110`) match with kernel $kVer in window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("opd2415", "pad 3")) {
                out += RootEcosystemProject(
                    id = "rmd_tqmane_pad3",
                    name = "Root My Device (tqmane · Pad 3)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Shizuku · OnePlus Pad 3 专版",
                    transportLabelEn = "Shizuku · OnePlus Pad 3",
                    repoUrl = "https://github.com/tqmane/Root-My-Device",
                    supportTableUrl = "https://github.com/tqmane/Root-My-Device/blob/main/devices/oneplus-pad-3/README.md#supported-target",
                    summaryZh = "面向 OnePlus Pad 3 (`OPD2415`) 的 Shizuku GhostLock 临时 Root 应用。",
                    summaryEn = "Shizuku GhostLock temporary root targeting OnePlus Pad 3 (`OPD2415`).",
                    reasonZh = "精确命中 OnePlus Pad 3 (`OPD2415`) 与 GhostLock 兼容内核 $kVer。",
                    reasonEn = "Exact OnePlus Pad 3 (`OPD2415`) match with kernel $kVer in GhostLock window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("pkt110", "find x8s")) {
                out += RootEcosystemProject(
                    id = "oppo_jailbreak_pkt110",
                    name = "oppo-jailbreak (Find X8s)",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "设备端 RootNow · Find X8s 专版",
                    transportLabelEn = "On-device RootNow · Find X8s",
                    repoUrl = "https://github.com/tw0m8/oppo-jailbreak",
                    supportTableUrl = "https://github.com/tw0m8/oppo-jailbreak#readme",
                    summaryZh = "面向 OPPO Find X8s (`PKT110`) 实测通过的 GhostLock 临时 Root 应用。",
                    summaryEn = "Field-tested GhostLock temporary root app (`RootNow`) for OPPO Find X8s (`PKT110`).",
                    reasonZh = "精确命中 OPPO Find X8s (`PKT110`) 与 GhostLock 内核窗口 ($kVer)。",
                    reasonEn = "Exact OPPO Find X8s (`PKT110`) match with kernel $kVer in GhostLock window.",
                )
            }
            if (hasGhostLock && kv == 510 && ctx.matchesAnyToken("pgu110", "find n2")) {
                out += RootEcosystemProject(
                    id = "findn2_ksu_chain",
                    name = "findn2-ksu-chain (OPPO Find N2)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "OPPO Find N2 (5.10) 专版",
                    transportLabelEn = "OPPO Find N2 (5.10)",
                    repoUrl = "https://github.com/pubglite55/findn2-ksu-chain",
                    supportTableUrl = "https://github.com/pubglite55/findn2-ksu-chain#readme",
                    summaryZh = "面向 OPPO Find N2 (`PGU110`, 5.10) 的 GhostLock + KernelSU LKM 临时 Root 链。",
                    summaryEn = "GhostLock + self-built KernelSU LKM temp-root chain for OPPO Find N2 (`PGU110`).",
                    reasonZh = "精确命中 OPPO Find N2 (`PGU110`) 且内核 $kVer 属于 5.10 区间。",
                    reasonEn = "Exact OPPO Find N2 (`PGU110`) match on 5.10 kernel ($kVer).",
                )
            }
            if (hasAdreno && kv == 510 && ctx.matchesAnyToken("pfem00", "find x5 pro")) {
                out += RootEcosystemProject(
                    id = "adreno_find_x5_pro",
                    name = "CVE-2025-21479-FX5P (Find X5 Pro)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.ADRENO_21479.shortLabel,
                    transportLabelZh = "OPPO Find X5 Pro (5.10) 专版",
                    transportLabelEn = "OPPO Find X5 Pro (5.10)",
                    repoUrl = "https://github.com/diyiqiuye/CVE-2025-21479-FX5P",
                    supportTableUrl = "https://github.com/diyiqiuye/CVE-2025-21479-FX5P#readme",
                    summaryZh = "针对 OPPO Find X5 Pro (`PFEM00`, 5.10) 的 Adreno KGSL -> KernelSU 临时 Root。",
                    summaryEn = "Adreno KGSL CVE-2025-21479 -> KernelSU temp root for OPPO Find X5 Pro (`PFEM00`).",
                    reasonZh = "精确命中 OPPO Find X5 Pro (`PFEM00`)、5.10 内核与 2025-06 前补丁窗口。",
                    reasonEn = "Exact OPPO Find X5 Pro (`PFEM00`) + 5.10 + pre-Jun-2025 SPL match.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("rmx5085", "gt 7t")) {
                out += RootEcosystemProject(
                    id = "ghostlock_rmx5085",
                    name = "ghostlock-rmx5085 (Realme GT 7T)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Realme GT 7T (RMX5085) 专版",
                    transportLabelEn = "Realme GT 7T (RMX5085)",
                    repoUrl = "https://github.com/Nixbones/ghostlock-rmx5085",
                    supportTableUrl = "https://github.com/Nixbones/ghostlock-rmx5085#readme",
                    summaryZh = "专为真我 GT 7T (`RMX5085`) 打造的 GhostLock 临时 Root 方案。",
                    summaryEn = "Dedicated GhostLock temporary root port for Realme GT 7T (`RMX5085`).",
                    reasonZh = "精确命中 Realme GT 7T (`RMX5085`) 与 GhostLock 兼容内核 $kVer。",
                    reasonEn = "Exact Realme GT 7T (`RMX5085`) match with kernel $kVer in window.",
                )
            }
        }

        // --- Nothing exact models ---
        if (ctx.matchesBrand("nothing")) {
            if (hasTimer && kv == 601 && ctx.matchesAnyToken("asteroids", "a059", "3a")) {
                out += RootEcosystemProject(
                    id = "asteroids_98260",
                    name = "CVE-2026-98260-Asteroids (Phone 3a)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Nothing Phone (3a)/(3a) Pro 专版",
                    transportLabelEn = "Nothing Phone (3a)/(3a) Pro",
                    repoUrl = "https://github.com/arkylin/CVE-2026-98260-Asteroids",
                    supportTableUrl = "https://github.com/arkylin/CVE-2026-98260-Asteroids#readme",
                    summaryZh = "专为 Nothing Phone (3a)/(3a) Pro (6.1 内核) 打造的 CVE-2026-98260 + KernelSU `.ko` 临时 Root。",
                    summaryEn = "Dedicated CVE-2026-98260 temp root for Nothing Phone (3a)/(3a) Pro on 6.1 kernel.",
                    reasonZh = "精确命中 Nothing Phone (3a) 且内核 $kVer 为 6.1 分支。",
                    reasonEn = "Exact Nothing Phone (3a) match on 6.1 kernel ($kVer).",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("asteroids", "a059", "3a")) {
                out += RootEcosystemProject(
                    id = "rmd_tqmane_nothing3a",
                    name = "Root My Device (tqmane · Phone 3a)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Shizuku · Nothing Phone (3a) 专版",
                    transportLabelEn = "Shizuku · Nothing Phone (3a)",
                    repoUrl = "https://github.com/tqmane/Root-My-Device",
                    supportTableUrl = "https://github.com/tqmane/Root-My-Device/blob/main/devices/nothing-phone-3a/README.md#supported-target",
                    summaryZh = "面向 Nothing Phone (3a) 的 Shizuku GhostLock 临时 Root 应用。",
                    summaryEn = "Shizuku GhostLock temporary root targeting Nothing Phone (3a).",
                    reasonZh = "精确命中 Nothing Phone (3a) 与 GhostLock 内核窗口 ($kVer)。",
                    reasonEn = "Exact Nothing Phone (3a) match with kernel $kVer in GhostLock window.",
                )
            }
        }

        // --- Honor exact models ---
        if (ctx.matchesBrand("honor")) {
            if (hasTimer && kv == 618 && ctx.matchesAnyToken("brm-an00")) {
                out += RootEcosystemProject(
                    id = "honor_brm_an00",
                    name = "CVE-2026-98260-BRM-AN00 (Honor Win2)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "HONOR Win2 (6.18) 专版",
                    transportLabelEn = "HONOR Win2 (6.18)",
                    repoUrl = "https://github.com/sganggs/CVE-2026-98260-BRM-AN00",
                    supportTableUrl = "https://github.com/sganggs/CVE-2026-98260-BRM-AN00#readme",
                    summaryZh = "针对 HONOR Win2 (`BRM-AN00`, 6.18, MagicOS 11) 的 CVE-2026-98260 -> BakaSU 临时 Root。",
                    summaryEn = "CVE-2026-98260 -> BakaSU temp root for HONOR Win2 (`BRM-AN00`, 6.18).",
                    reasonZh = "精确命中 HONOR Win2 (`BRM-AN00`) 与 6.18 内核 ($kVer)。",
                    reasonEn = "Exact HONOR Win2 (`BRM-AN00`) and 6.18 kernel ($kVer) match.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("anb-an00", "honor 80 pro")) {
                out += RootEcosystemProject(
                    id = "honor_anb_root",
                    name = "ANB Root (HONOR 80 Pro)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Shizuku · HONOR 80 Pro 专版",
                    transportLabelEn = "Shizuku · HONOR 80 Pro",
                    repoUrl = "https://github.com/Chuniex-0631/honor-anb-an00-root",
                    supportTableUrl = "https://github.com/Chuniex-0631/honor-anb-an00-root#readme",
                    summaryZh = "专为荣耀 80 Pro 直屏版 (`ANB-AN00`) 打造的 GhostLock Shizuku 临时 Root。",
                    summaryEn = "GhostLock Shizuku temporary root port for HONOR 80 Pro Flat (`ANB-AN00`).",
                    reasonZh = "精确命中 HONOR 80 Pro (`ANB-AN00`) 与 GhostLock 兼容内核 ($kVer)。",
                    reasonEn = "Exact HONOR 80 Pro (`ANB-AN00`) match with kernel $kVer in window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("rea-an00", "honor 90")) {
                out += RootEcosystemProject(
                    id = "honor90_ghostlock",
                    name = "GhostLock-Honor90-REA-AN00",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "HONOR 90 (REA-AN00) 专版",
                    transportLabelEn = "HONOR 90 (REA-AN00)",
                    repoUrl = "https://github.com/anVzdGFtb25/GhostLock-Honor90-REA-AN00",
                    supportTableUrl = "https://github.com/anVzdGFtb25/GhostLock-Honor90-REA-AN00#readme",
                    summaryZh = "面向荣耀 90 (`REA-AN00`) 的 GhostLock 临时 Root 适配。",
                    summaryEn = "GhostLock temporary root port for HONOR 90 (`REA-AN00`).",
                    reasonZh = "精确命中 HONOR 90 (`REA-AN00`) 与 GhostLock 内核窗口 ($kVer)。",
                    reasonEn = "Exact HONOR 90 (`REA-AN00`) match with kernel $kVer in window.",
                )
            }
            if (hasGhostLock && ctx.matchesAnyToken("fne-an00", "lsa-an00", "tna-an00", "honor 70", "honor 60")) {
                out += RootEcosystemProject(
                    id = "honor_fne_ghostlock",
                    name = "GhostLock-HonorFne (Honor 60 / 70)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "HONOR 60 / 70 系列专版",
                    transportLabelEn = "HONOR 60 / 70 series",
                    repoUrl = "https://github.com/MSEDGE-CORE/GhostLock-HonorFne",
                    supportTableUrl = "https://github.com/MSEDGE-CORE/GhostLock-HonorFne#readme",
                    summaryZh = "面向荣耀 70 / 60 / 60 Pro 的 GhostLock 临时 Root 适配。",
                    summaryEn = "GhostLock temporary root port for HONOR 70 / 60 / 60 Pro.",
                    reasonZh = "精确命中荣耀 60/70 机型与 GhostLock 兼容内核 ($kVer)。",
                    reasonEn = "Exact HONOR 60/70 match with kernel $kVer in GhostLock window.",
                )
            }
        }

        // --- Other brands exact models (ASUS / Sony / Meizu / Lenovo / Huawei) ---
        if (hasGhostLock && ctx.matchesBrand("asus") && ctx.matchesAnyToken("ai2202", "zenfone 9", "zenfone9")) {
            out += RootEcosystemProject(
                id = "zenfone9_ghostlock",
                name = "zenfone9-ghostlock (ASUS Zenfone 9)",
                category = ProjectCategory.ADB_PC_TEMP_ROOT,
                matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                transportLabelZh = "ASUS Zenfone 9 专版",
                transportLabelEn = "ASUS Zenfone 9",
                repoUrl = "https://github.com/CKwasd/zenfone9-ghostlock",
                supportTableUrl = "https://github.com/CKwasd/zenfone9-ghostlock#readme",
                summaryZh = "面向 ASUS Zenfone 9 的 GhostLock 临时 Root 适配仓库。",
                summaryEn = "GhostLock temporary root port for ASUS Zenfone 9.",
                reasonZh = "精确命中 ASUS Zenfone 9 与 GhostLock 兼容内核 ($kVer)。",
                reasonEn = "Exact ASUS Zenfone 9 match with kernel $kVer in window.",
            )
        }
        if (anyLockedRoute && ctx.matchesBrand("sony") && ctx.matchesAnyToken("xq-ec", "xperia 1 vi")) {
            out += RootEcosystemProject(
                id = "xperia1vi_root",
                name = "xperia1vi-root (Xperia 1 VI)",
                category = ProjectCategory.ADB_PC_TEMP_ROOT,
                matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                transportLabelZh = "Sony Xperia 1 VI 专版",
                transportLabelEn = "Sony Xperia 1 VI",
                repoUrl = "https://github.com/RetributionByRevenue/xperia1vi-root",
                supportTableUrl = "https://github.com/RetributionByRevenue/xperia1vi-root#readme",
                summaryZh = "面向 Sony Xperia 1 VI 的临时 Root 适配仓库。",
                summaryEn = "Device-specific temporary root port for Sony Xperia 1 VI.",
                reasonZh = "精确命中 Sony Xperia 1 VI 与兼容内核 ($kVer)。",
                reasonEn = "Exact Sony Xperia 1 VI match with kernel $kVer.",
            )
        }
        if (hasGhostLock && ctx.matchesBrand("meizu")) {
            if (ctx.matchesAnyToken("m461", "meizu 21")) {
                out += RootEcosystemProject(
                    id = "meizu21_ghostlock",
                    name = "meizu21-ghostlock-root (Meizu 21)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "魅族 21 专版",
                    transportLabelEn = "Meizu 21",
                    repoUrl = "https://github.com/ymh001/meizu21-ghostlock-root",
                    supportTableUrl = "https://github.com/ymh001/meizu21-ghostlock-root#readme",
                    summaryZh = "专为魅族 21 适配的 GhostLock 临时 Root 工具。",
                    summaryEn = "GhostLock temporary root port for Meizu 21.",
                    reasonZh = "精确命中 Meizu 21 且内核 $kVer 位于 GhostLock 窗口。",
                    reasonEn = "Exact Meizu 21 match with kernel $kVer in GhostLock window.",
                )
            } else if (kv == 515 && ctx.matchesAnyToken("m391", "20 pro", "20pro")) {
                out += RootEcosystemProject(
                    id = "meizu20pro_temp_root",
                    name = "meizu20pro-temp-root (Meizu 20 Pro)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "魅族 20 Pro (5.15) 专版",
                    transportLabelEn = "Meizu 20 Pro (5.15)",
                    repoUrl = "https://github.com/h5hg6vy8nt-hue/meizu20pro-temp-root",
                    supportTableUrl = "https://github.com/h5hg6vy8nt-hue/meizu20pro-temp-root#readme",
                    summaryZh = "专为魅族 20 Pro (5.15 内核, Flyme 12.6/12.7) 打造的临时 Root。",
                    summaryEn = "Temporary root port for Meizu 20 Pro (5.15, Flyme 12.6/12.7).",
                    reasonZh = "精确命中 Meizu 20 Pro 与 5.15 内核 ($kVer)。",
                    reasonEn = "Exact Meizu 20 Pro match on 5.15 kernel ($kVer).",
                )
            }
        }
        if (ctx.matchesBrand("lenovo")) {
            if (hasTimer && kv == 601 && ctx.matchesAnyToken("tb710fu")) {
                out += RootEcosystemProject(
                    id = "lenovo_tb710fu",
                    name = "cve-2026-98260-tb710fu (Tab Pro GT)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Lenovo TB710FU (6.1) 专版",
                    transportLabelEn = "Lenovo TB710FU (6.1)",
                    repoUrl = "https://github.com/aoxzh/cve-2026-98260-tb710fu",
                    supportTableUrl = "https://github.com/aoxzh/cve-2026-98260-tb710fu#readme",
                    summaryZh = "面向联想 Tab Pro GT (`TB710FU`, 6.1) 的 CVE-2026-98260 临时 Root。",
                    summaryEn = "CVE-2026-98260 temp root for Lenovo Tab Pro GT (`TB710FU`, 6.1).",
                    reasonZh = "精确命中 `TB710FU` 与 6.1 内核 ($kVer)。",
                    reasonEn = "Exact `TB710FU` and 6.1 kernel ($kVer) match.",
                )
            } else if (hasGhostLock && kv == 510 && ctx.matchesAnyToken("tb320fc")) {
                out += RootEcosystemProject(
                    id = "lenovo_tb320fc",
                    name = "tb320fc-temp-root (Legion Y700)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "拯救者 Y700 (TB320FC) 专版",
                    transportLabelEn = "Legion Y700 (TB320FC)",
                    repoUrl = "https://github.com/armyja/tb320fc-temp-root",
                    supportTableUrl = "https://github.com/armyja/tb320fc-temp-root#readme",
                    summaryZh = "面向联想拯救者 Y700 (`TB320FC`, 5.10) 的临时 Root 方案。",
                    summaryEn = "Temporary root port for Lenovo Legion Y700 (`TB320FC`, 5.10).",
                    reasonZh = "精确命中 `TB320FC` 与 5.10 内核 ($kVer)。",
                    reasonEn = "Exact `TB320FC` and 5.10 kernel ($kVer) match.",
                )
            }
        }
        if (hasGhostLock && ctx.matchesBrand("huawei") && ctx.matchesAnyToken("jad-al00", "p50 pro")) {
            out += RootEcosystemProject(
                id = "huawei_p50pro_ghostlock",
                name = "GhostLock-P50Pro-JAD-AL00",
                category = ProjectCategory.ADB_PC_TEMP_ROOT,
                matchLevel = CompatibilityMatchLevel.EXACT_DEVICE,
                routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                transportLabelZh = "Huawei P50 Pro (JAD-AL00) 专版",
                transportLabelEn = "Huawei P50 Pro (JAD-AL00)",
                repoUrl = "https://github.com/anVzdGFtb25/GhostLock-P50Pro-JAD-AL00",
                supportTableUrl = "https://github.com/anVzdGFtb25/GhostLock-P50Pro-JAD-AL00#readme",
                summaryZh = "面向华为 P50 Pro (`JAD-AL00`) 的 GhostLock 临时 Root 适配。",
                summaryEn = "GhostLock temporary root port for Huawei P50 Pro (`JAD-AL00`).",
                reasonZh = "精确命中 Huawei P50 Pro (`JAD-AL00`) 与 GhostLock 兼容内核 ($kVer)。",
                reasonEn = "Exact Huawei P50 Pro (`JAD-AL00`) match with kernel $kVer in window.",
            )
        }
    }

    private fun collectBrandKernelMatches(
        ctx: DeviceMatchContext,
        kv: Int,
        kVer: String,
        hasDirtyFrag: Boolean,
        hasGhostLock: Boolean,
        hasTimer: Boolean,
        out: MutableList<RootEcosystemProject>,
    ) {
        // --- Samsung ---
        if (ctx.matchesBrand("samsung")) {
            if (hasDirtyFrag) {
                out += RootEcosystemProject(
                    id = "dirtyfrag_samsung",
                    name = "DirtyFrag",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端运行 · 免 Shizuku · Samsung 首选",
                    transportLabelEn = "On-device · No Shizuku · Samsung primary",
                    repoUrl = "https://github.com/mitschud/DirtyFrag",
                    supportTableUrl = "https://github.com/mitschud/DirtyFrag/releases",
                    summaryZh = "面向三星 Galaxy 优化的 DirtyFrag 设备端临时 Root 加载器，无需 Shizuku，配合 diabl0w KernelSU 使用。",
                    summaryEn = "Samsung-focused on-device DirtyFrag loader (no Shizuku); pair with diabl0w's KernelSU.",
                    reasonZh = "Samsung 设备 + GKI 内核 $kVer 低于 DirtyFrag 修复补丁线，无需依赖竞态重试。",
                    reasonEn = "Samsung device with GKI kernel $kVer below DirtyFrag fix floor (deterministic route).",
                )
            }
            if (hasDirtyFrag || hasGhostLock) {
                out += RootEcosystemProject(
                    id = "root_my_galaxy_next",
                    name = "Root My Galaxy Next",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = "DirtyFrag + GhostLock",
                    transportLabelZh = "设备端 / 无线 ADB / Shizuku",
                    transportLabelEn = "On-device / Wireless ADB / Shizuku",
                    repoUrl = "https://github.com/rushiranpise/Root-My-Galaxy-Next",
                    supportTableUrl = "https://github.com/rushiranpise/Root-My-Galaxy-Payloads/blob/main/support/targets-v3.json",
                    summaryZh = "三星 Galaxy 多通道临时 Root 应用，支持 GhostLock 与 DirtyFrag，内置 KernelSU / Next / BakaSU 载荷。",
                    summaryEn = "Multi-route Samsung Galaxy temp-root app supporting DirtyFrag & GhostLock with multiple KSU flavours.",
                    reasonZh = "Samsung 设备 + 内核 $kVer 命中 DirtyFrag/GhostLock 区间，可按构建号在 `targets-v3.json` 核对。",
                    reasonEn = "Samsung device with kernel $kVer in DirtyFrag/GhostLock range; verify build in `targets-v3.json`.",
                )
            }
            if (hasTimer) {
                out += RootEcosystemProject(
                    id = "samtimer",
                    name = "SamTimer",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "需 Shizuku · KernelSU-Next 延迟加载",
                    transportLabelEn = "Requires Shizuku · KernelSU-Next late-load",
                    repoUrl = "https://github.com/Leo141212/SamTimer",
                    supportTableUrl = "https://github.com/Leo141212/SamTimer#overview",
                    summaryZh = "三星 Galaxy 专用 CVE-2026-98260 Shizuku 临时 Root 应用，自动加载 KernelSU-Next。",
                    summaryEn = "Samsung Galaxy CVE-2026-98260 Shizuku launcher loading KernelSU-Next (`ksud-next-generic-kdp`).",
                    reasonZh = "Samsung 设备 + 内核 $kVer 低于 CVE-2026-98260 修复补丁线。",
                    reasonEn = "Samsung device with kernel $kVer below CVE-2026-98260 upstream fix floor.",
                )
            }
            return
        }

        // --- Google Pixel ---
        if (ctx.matchesBrand("google", "pixel")) {
            if (hasTimer) {
                out += RootEcosystemProject(
                    id = "timerroot_pixel",
                    name = "TimerRoot",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "需 Shizuku · 支持 4KB / 16KB 页大小",
                    transportLabelEn = "Requires Shizuku · 4KB & 16KB profiles",
                    repoUrl = "https://github.com/MVN123123123123123/TimerRoot",
                    supportTableUrl = "https://github.com/MVN123123123123123/TimerRoot/blob/main/docs/supported-devices.md",
                    summaryZh = "面向 Pixel 6–11 的 CVE-2026-98260 Shizuku 临时 Root 工具，支持 4KB 与 16KB 内存页配置。",
                    summaryEn = "Pixel 6–11 CVE-2026-98260 Shizuku temp-root app supporting 4 KB and 16 KB page sizes.",
                    reasonZh = "Google Pixel 设备 + 内核 $kVer（${ctx.pageSizeKb}KB 页）处于 CVE-2026-98260 窗口。",
                    reasonEn = "Google Pixel with kernel $kVer (${ctx.pageSizeKb}KB page) inside CVE-2026-98260 window.",
                )
            }
            if (hasGhostLock) {
                out += RootEcosystemProject(
                    id = "root_my_pixel",
                    name = "Root My Pixel",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "需 Shizuku · Pixel 6–11",
                    transportLabelEn = "Requires Shizuku · Pixel 6–11",
                    repoUrl = "https://github.com/alex193a/Root-My-Pixel",
                    supportTableUrl = "https://github.com/alex193a/Root-My-Pixel#supported-devices--build-profiles",
                    summaryZh = "面向 Pixel 6–11 的 GhostLock 临时 Root 启动器，按精确构建号匹配 Profile。",
                    summaryEn = "GhostLock temporary root app for Pixel 6–11 keyed by exact build profile.",
                    reasonZh = "Google Pixel 设备 + 内核 $kVer 低于 GhostLock 修复补丁线，请核对 Build Profile。",
                    reasonEn = "Google Pixel with kernel $kVer below GhostLock fix floor; verify exact build profile.",
                )
            }
            if (hasDirtyFrag) {
                out += RootEcosystemProject(
                    id = "dfroot_pixel",
                    name = "DFRoot",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端运行 · 免 Shizuku",
                    transportLabelEn = "On-device · No Shizuku",
                    repoUrl = "https://github.com/diabl0w/DFRoot",
                    supportTableUrl = "https://github.com/diabl0w/DFRoot#readme",
                    summaryZh = "通用 GKI DirtyFrag 设备端临时 Root 加载器，支持免 Shizuku 动态加载 KernelSU。",
                    summaryEn = "Manager-agnostic on-device DirtyFrag GKI temp-root loader without Shizuku.",
                    reasonZh = "Pixel GKI 内核 $kVer 处于 DirtyFrag 兼容窗口。",
                    reasonEn = "Pixel GKI kernel $kVer falls within the DirtyFrag compatibility window.",
                )
            }
            return
        }

        // --- vivo / iQOO ---
        if (ctx.matchesBrand("vivo", "iqoo")) {
            if (hasDirtyFrag) {
                out += RootEcosystemProject(
                    id = "dirtyfalg_vr",
                    name = "DirtyFalg-vr (vivo / iQOO 专版)",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端免 Shizuku · 自动解除 vr.ko 限制",
                    transportLabelEn = "On-device · No Shizuku · vr.ko disarm",
                    repoUrl = "https://github.com/DONGDERS/DirtyFalg-vr",
                    supportTableUrl = "https://github.com/DONGDERS/DirtyFalg-vr#readme",
                    summaryZh = "专为 vivo / iQOO 强化的 DirtyFrag 分支，内置 `vr.ko` 解除与 5.10–6.18 LKM 矩阵。",
                    summaryEn = "Hardened DirtyFrag fork for vivo/iQOO with `vr.ko` tracepoint disarm and GKI 5.10–6.18 LKMs.",
                    reasonZh = "vivo/iQOO 设备 + GKI 内核 $kVer 处于 DirtyFrag 窗口，专为处理 vivo `vr.ko` 机制设计。",
                    reasonEn = "vivo/iQOO with GKI kernel $kVer in DirtyFrag window; handles vivo `vr.ko` protection.",
                )
            }
            if (hasDirtyFrag || hasGhostLock) {
                out += RootEcosystemProject(
                    id = "root_my_vivo",
                    name = "RootMyVivo",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = "GhostLock + DirtyFrag",
                    transportLabelZh = "Shizuku / ADB · vivo / iQOO 目录",
                    transportLabelEn = "Shizuku / ADB · vivo / iQOO catalog",
                    repoUrl = "https://github.com/zenyxx-xd/RootMyVivo",
                    supportTableUrl = "https://github.com/zenyxx-xd/RootMyVivo-Payloads/blob/main/catalog/devices.json",
                    summaryZh = "vivo / iQOO 专属临时 Root 加载器，内置按型号与内核索引的 `devices.json` 支持表。",
                    summaryEn = "Dedicated vivo/iQOO temp-root loader with structured `devices.json` target catalog.",
                    reasonZh = "vivo/iQOO 设备 + 内核 $kVer 命中 GhostLock/DirtyFrag 窗口，可在 `devices.json` 精查机型。",
                    reasonEn = "vivo/iQOO with kernel $kVer in GhostLock/DirtyFrag window; check `devices.json`.",
                )
            }
            if (hasDirtyFrag || hasGhostLock || hasTimer) {
                out += RootEcosystemProject(
                    id = "yuehong_assistant",
                    name = "yuehong-privilege-assistant",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = "DirtyFalg-vr + GhostLock + 98260",
                    transportLabelZh = "无线调试 / OTG · vivo / iQOO 多方案",
                    transportLabelEn = "Wireless ADB / OTG · vivo / iQOO multi-route",
                    repoUrl = "https://github.com/qq2070006042-create/yuehong-privilege-assistant",
                    supportTableUrl = "https://github.com/qq2070006042-create/yuehong-privilege-assistant#readme",
                    summaryZh = "集成 DirtyFalg-vr、GhostLock、GhostKey 与 vivo/iQOO OTG 模式的综合临时 Root 启动器。",
                    summaryEn = "Multi-method vivo/iQOO launcher integrating DirtyFalg-vr, GhostLock, and GhostKey.",
                    reasonZh = "vivo/iQOO ARM64 设备 + 内核 $kVer 命中其内置多通道临时 Root 之一。",
                    reasonEn = "vivo/iQOO ARM64 with kernel $kVer matching one of its integrated temporary root routes.",
                )
            }
            return
        }

        // --- OnePlus / OPPO / Realme ---
        if (ctx.matchesBrand("oneplus", "oppo", "realme")) {
            if (hasTimer) {
                out += RootEcosystemProject(
                    id = "shark_oplus",
                    name = "Shark (OnePlus / OPPO / Realme)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Shizuku / Stellar · 7 种 KSU 管理器热切换",
                    transportLabelEn = "Shizuku / Stellar · 7 KSU managers",
                    repoUrl = "https://github.com/kpgc10kai/Shark",
                    supportTableUrl = "https://github.com/kpgc10kai/Shark#readme",
                    summaryZh = "覆盖一加 / OPPO / 真我多条 6.1–6.18 内核链的一键 CVE-2026-98260 临时 Root 工具。",
                    summaryEn = "One-tap CVE-2026-98260 temp root with hot manager switching for OnePlus/OPPO/Realme.",
                    reasonZh = "欧加系设备 + 内核 $kVer 处于 CVE-2026-98260 兼容窗口，请核对仓库内核链列表。",
                    reasonEn = "OnePlus/OPPO/Realme with kernel $kVer in CVE-2026-98260 window; check kernel chain table.",
                )
            }
            if (hasGhostLock && ctx.matchesBrand("oneplus", "oppo")) {
                out += RootEcosystemProject(
                    id = "ghostlock_oneplus",
                    name = "ghostlock-oneplus",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "PC ADB / Anchor · 一加 / OPPO",
                    transportLabelEn = "PC ADB / Anchor · OnePlus / OPPO",
                    repoUrl = "https://github.com/JoinChang/ghostlock-oneplus",
                    supportTableUrl = "https://github.com/JoinChang/ghostlock-oneplus#supported-devices",
                    summaryZh = "面向一加与 OPPO 的 GhostLock 临时 Root 方案，含栈布局检测与自动偏移提取脚本。",
                    summaryEn = "GhostLock temp-root suite for OnePlus & OPPO with stack-layout feasibility checks.",
                    reasonZh = "一加/OPPO 设备 + 内核 $kVer 处于 GhostLock 窗口，可对照已验证设备列表核验。",
                    reasonEn = "OnePlus/OPPO with kernel $kVer in GhostLock window; verify in supported-devices table.",
                )
            }
            if (hasDirtyFrag) {
                out += RootEcosystemProject(
                    id = "dfroot_oplus",
                    name = "DFRoot",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端运行 · 免 Shizuku",
                    transportLabelEn = "On-device · No Shizuku",
                    repoUrl = "https://github.com/diabl0w/DFRoot",
                    supportTableUrl = "https://github.com/diabl0w/DFRoot#readme",
                    summaryZh = "通用 GKI DirtyFrag 设备端加载器，适用于支持 KMI LKM 的一加 / OPPO / 真我设备。",
                    summaryEn = "On-device DirtyFrag GKI loader applicable to eligible OnePlus/OPPO/Realme KMIs.",
                    reasonZh = "GKI 内核 $kVer 处于 DirtyFrag 兼容窗口。",
                    reasonEn = "GKI kernel $kVer is inside the DirtyFrag compatibility window.",
                )
            }
            return
        }

        // --- Xiaomi / Redmi / POCO ---
        if (ctx.matchesBrand("xiaomi", "redmi", "poco")) {
            if (hasTimer) {
                out += RootEcosystemProject(
                    id = "shark_xiaomi",
                    name = "Shark (Xiaomi / Redmi / POCO)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Shizuku / Stellar · 6.1–6.18 内核链",
                    transportLabelEn = "Shizuku / Stellar · 6.1–6.18 chains",
                    repoUrl = "https://github.com/kpgc10kai/Shark",
                    supportTableUrl = "https://github.com/kpgc10kai/Shark#readme",
                    summaryZh = "覆盖小米 / 红米 / POCO 多条 6.1–6.18 内核链的一键 CVE-2026-98260 临时 Root 工具。",
                    summaryEn = "CVE-2026-98260 one-tap temporary root supporting selected Xiaomi/Redmi/POCO kernel chains.",
                    reasonZh = "小米系设备 + 内核 $kVer 处于 CVE-2026-98260 窗口，需核对仓库支持的精确内核版本。",
                    reasonEn = "Xiaomi/Redmi/POCO with kernel $kVer in CVE-2026-98260 window; verify exact chain.",
                )
            }
            if (hasDirtyFrag) {
                out += RootEcosystemProject(
                    id = "dfroot_xiaomi",
                    name = "DFRoot",
                    category = ProjectCategory.ON_DEVICE_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.DIRTY_FRAG.shortLabel,
                    transportLabelZh = "设备端运行 · 免 Shizuku",
                    transportLabelEn = "On-device · No Shizuku",
                    repoUrl = "https://github.com/diabl0w/DFRoot",
                    supportTableUrl = "https://github.com/diabl0w/DFRoot#readme",
                    summaryZh = "通用 GKI DirtyFrag 设备端加载器，免 Shizuku 动态加载 KernelSU。",
                    summaryEn = "Manager-agnostic on-device DirtyFrag GKI loader with KernelSU late-load.",
                    reasonZh = "小米系 GKI 内核 $kVer 低于 DirtyFrag 修复补丁线。",
                    reasonEn = "Xiaomi GKI kernel $kVer is below the DirtyFrag fix floor.",
                )
            }
            if (hasGhostLock) {
                out += RootEcosystemProject(
                    id = "ghostlock_app_xiaomi",
                    name = "GhostLock App",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "设备端 / Shizuku · 内置小米/红米 Profile",
                    transportLabelEn = "On-device / Shizuku · Xiaomi/Redmi profiles",
                    repoUrl = "https://github.com/YuKongA/ghostlock-app",
                    supportTableUrl = "https://github.com/YuKongA/ghostlock-app/blob/main/docs/kernel_profiles/SUPPORTED_DEVICES.md",
                    summaryZh = "内置多款小米 / 红米 `uname -r` 内核配置文件的 GhostLock 临时 Root 应用。",
                    summaryEn = "GhostLock app with built-in Xiaomi/Redmi `uname -r` kernel profiles.",
                    reasonZh = "小米系设备 + 内核 $kVer 位于 GhostLock 窗口，可直接在支持表中检索完整 `uname -r`。",
                    reasonEn = "Xiaomi/Redmi with kernel $kVer in GhostLock window; match exact `uname -r` in profile table.",
                )
                out += RootEcosystemProject(
                    id = "ghostlock_oneplus_xiaomi",
                    name = "ghostlock-oneplus (含 Xiaomi 适配)",
                    category = ProjectCategory.ADB_PC_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "PC ADB · 一加 / OPPO / 小米",
                    transportLabelEn = "PC ADB · OnePlus / OPPO / Xiaomi",
                    repoUrl = "https://github.com/JoinChang/ghostlock-oneplus",
                    supportTableUrl = "https://github.com/JoinChang/ghostlock-oneplus#supported-devices",
                    summaryZh = "同时覆盖多款小米高通机型的 GhostLock ADB 临时 Root 方案与偏移提取工具。",
                    summaryEn = "GhostLock ADB temporary root supporting verified OnePlus, OPPO, and Xiaomi targets.",
                    reasonZh = "小米系设备 + 内核 $kVer 位于 GhostLock 兼容窗口。",
                    reasonEn = "Xiaomi/Redmi with kernel $kVer inside GhostLock window.",
                )
            }
            return
        }

        // --- Honor ---
        if (ctx.matchesBrand("honor")) {
            if (hasGhostLock || hasTimer) {
                out += RootEcosystemProject(
                    id = "extractkit_honor",
                    name = "ExtractKit (Honor / MagicOS 74 核校准)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = "MagicOS Kernel Calibration",
                    transportLabelZh = "Honor / MagicOS 专用 · g<hash> 严格匹配",
                    transportLabelEn = "Honor / MagicOS · strict g<hash> profiles",
                    repoUrl = "https://github.com/qq2770355800/ExtractKit",
                    supportTableUrl = "https://github.com/qq2770355800/ExtractKit/blob/main/docs/supported-kernels.md",
                    summaryZh = "专为荣耀 MagicOS 设计的 74 份内核配置与偏移校准工具集，支持严格 `g<hash>` 核对。",
                    summaryEn = "Honor/MagicOS kernel calibration toolkit with 74 `g<hash>`-strict kernel profiles.",
                    reasonZh = "Honor 设备 + 内核 $kVer 处于兼容区间，可在 `supported-kernels.md` 核对完整版本哈希。",
                    reasonEn = "Honor device with kernel $kVer in range; verify exact hash in `supported-kernels.md`.",
                )
            }
            if (hasGhostLock) {
                out += RootEcosystemProject(
                    id = "honeclick_honor",
                    name = "HOneClick (Honor GhostLock)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                    transportLabelZh = "Honor 设备专用 · GhostLock",
                    transportLabelEn = "Honor devices · GhostLock",
                    repoUrl = "https://github.com/superboyyy/HOneClick",
                    supportTableUrl = "https://github.com/superboyyy/HOneClick#readme",
                    summaryZh = "面向多款荣耀机型的 GhostLock 一键临时 Root 适配工具。",
                    summaryEn = "GhostLock temporary root launcher tailored for Honor devices.",
                    reasonZh = "Honor 设备 + 内核 $kVer 处于 GhostLock 兼容窗口。",
                    reasonEn = "Honor device with kernel $kVer inside GhostLock window.",
                )
            }
            return
        }

        // --- Motorola ---
        if (ctx.matchesBrand("motorola", "moto")) {
            if (hasTimer) {
                out += RootEcosystemProject(
                    id = "shark_moto",
                    name = "Shark-Moto (Motorola)",
                    category = ProjectCategory.SHIZUKU_TEMP_ROOT,
                    matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                    routeLabel = TempRootRoute.TIMER_98260.shortLabel,
                    transportLabelZh = "Shizuku · Motorola 内核链扩展版",
                    transportLabelEn = "Shizuku · Motorola kernel chains",
                    repoUrl = "https://github.com/CYB3R0ID694/Shark-Moto",
                    supportTableUrl = "https://github.com/CYB3R0ID694/Shark-Moto#readme",
                    summaryZh = "将 Shark CVE-2026-98260 内核链扩展至 Motorola 机型的临时 Root 分支。",
                    summaryEn = "Multi-brand Shark fork extending CVE-2026-98260 kernel chains to Motorola.",
                    reasonZh = "Motorola 设备 + 内核 $kVer 位于 CVE-2026-98260 兼容窗口。",
                    reasonEn = "Motorola device with kernel $kVer inside CVE-2026-98260 window.",
                )
            }
            return
        }

        // --- Amazon Fire / TCL ---
        if (ctx.matchesBrand("amazon", "tcl") && hasGhostLock && kv in 404..515) {
            out += RootEcosystemProject(
                id = "r0rt1z2_ghostlock",
                name = "R0rt1z2/GhostLock (Fire / TCL)",
                category = ProjectCategory.ADB_PC_TEMP_ROOT,
                matchLevel = CompatibilityMatchLevel.BRAND_KERNEL,
                routeLabel = TempRootRoute.GHOST_LOCK.shortLabel,
                transportLabelZh = "PC ADB · 4.4 / 4.14 / 5.4 / 5.10 / 5.15 分支",
                transportLabelEn = "PC ADB · 4.4–5.15 kernel branches",
                repoUrl = "https://github.com/R0rt1z2/GhostLock",
                supportTableUrl = "https://github.com/R0rt1z2/GhostLock#readme",
                summaryZh = "针对 Amazon Fire 与 TCL 设备按内核分支维护的 GhostLock 临时 Root 仓库。",
                summaryEn = "Per-kernel-branch GhostLock temp-root repository for Amazon Fire and TCL devices.",
                reasonZh = "命中 Amazon/TCL 设备且内核 $kVer 属于仓库维护的 4.4–5.15 分支。",
                reasonEn = "Amazon/TCL device with kernel $kVer matching maintained 4.4–5.15 branches.",
            )
        }
    }

    private fun formatKernelShort(kernel: KernelVersionInfo): String =
        if (kernel.major > 0) {
            val ver = "${kernel.major}.${kernel.minor}.${kernel.patch}"
            if (kernel.gkiBranch.startsWith("android")) "${kernel.gkiBranch} ($ver)" else ver
        } else {
            kernel.raw.ifBlank { "unknown" }
        }
}
