package com.openminis.app.sandbox.root

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.openminis.app.offload.ShizukuManager
import java.io.File

/**
 * Precision match tier for a temporary-root project evaluated against the device's
 * concrete brand, model/codename, kernel patch version, GKI/KMI branch, and Bootloader state.
 */
enum class CompatibilityMatchLevel {
    EXACT_DEVICE,
    BRAND_KERNEL,
    TETHERED_TEMP_BOOT,
    KERNEL_GENERIC,
}

/**
 * Delivery / execution style of a matched temporary-root project.
 */
enum class ProjectCategory {
    ON_DEVICE_TEMP_ROOT,
    SHIZUKU_TEMP_ROOT,
    ADB_PC_TEMP_ROOT,
    TETHERED_TEMP_BOOT,
}

/**
 * Parsed Linux kernel release string (`uname -r`) including Android GKI/KMI classification.
 */
data class KernelVersionInfo(
    val raw: String,
    val major: Int,
    val minor: Int,
    val patch: Int,
    val isGki: Boolean,
    val gkiBranch: String,
) {
    /** Compact numeric version key (e.g. 6.1 -> 601, 5.15 -> 515) for range checks. */
    val majorMinorCode: Int get() = major * 100 + minor
}

/**
 * Specifically matched open-source temporary-root project for the current device.
 */
data class RootEcosystemProject(
    val id: String,
    val name: String,
    val category: ProjectCategory,
    val matchLevel: CompatibilityMatchLevel,
    val routeLabel: String,
    val transportLabelZh: String,
    val transportLabelEn: String,
    val repoUrl: String,
    val supportTableUrl: String,
    val summaryZh: String,
    val summaryEn: String,
    val reasonZh: String,
    val reasonEn: String,
)

/**
 * Device hardware, kernel, Bootloader, SELinux, and temporary-root diagnostics snapshot.
 */
data class DeviceKernelReport(
    val brand: String,
    val model: String,
    val device: String,
    val soc: String,
    val abi: String,
    val androidRelease: String,
    val sdkInt: Int,
    val buildDisplayId: String,
    val securityPatch: String,
    val pageSizeKb: Int,
    val kernel: KernelVersionInfo,
    val verifiedBootState: String,
    val flashLocked: String,
    val selinuxMode: String,
    val rootSnapshot: RootSandboxSnapshot,
    val shizukuReady: Boolean,
    val suiDetected: Boolean,
    val eligibleRoutes: Set<TempRootRoute>,
    val matchedProjects: List<RootEcosystemProject>,
) {
    val isBootloaderUnlocked: Boolean
        get() = verifiedBootState.equals("orange", ignoreCase = true) || flashLocked == "0"
}

/**
 * Device Kernel & Temporary-Root Compatibility Diagnostics engine.
 *
 * Pure JVM-testable helpers ([parseKernelVersion], [evaluateProjects],
 * [buildAiAssistantPrompt], [buildAiSearchPrompt]) are decoupled from Android runtime
 * APIs so they can be verified directly in host unit tests.
 */
object TempRootDiagnostics {

    const val UPSTREAM_TRACKER_URL = "https://github.com/fynks/awesome-temporary-root"

    private val KERNEL_TRIPLE_REGEX = Regex("""(\d+)\.(\d+)(?:\.(\d+))?""")
    private val GKI_ANDROID_REGEX = Regex("""(?i)(?:^|[-_])android(1[2-9]|[2-9]\d)(?:[-_]|$)""")
    private val GKI_KEYWORD_REGEX = Regex("""(?i)(?:^|[-_.])gki(?:[-_.]|$)""")
    private val PROC_VERSION_RELEASE_REGEX = Regex("""Linux version\s+([^\s]+)""")

    private const val PROP_TIMEOUT_MS = 1_500L

    /**
     * Parse a Linux `uname -r` release string into [KernelVersionInfo], extracting
     * `major.minor.patch` and detecting Android GKI/KMI branches (e.g. `android14-6.1`).
     */
    fun parseKernelVersion(unameR: String): KernelVersionInfo {
        val raw = unameR.trim()
        if (raw.isEmpty()) {
            return KernelVersionInfo(
                raw = "",
                major = 0,
                minor = 0,
                patch = 0,
                isGki = false,
                gkiBranch = "",
            )
        }

        val tripleMatch = KERNEL_TRIPLE_REGEX.find(raw)
        val major = tripleMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minor = tripleMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val patch = tripleMatch?.groupValues?.getOrNull(3)?.toIntOrNull() ?: 0

        val androidMatch = GKI_ANDROID_REGEX.find(raw)
        val androidVer = androidMatch?.groupValues?.getOrNull(1)
        val hasGkiTag = androidVer != null || GKI_KEYWORD_REGEX.containsMatchIn(raw)
        val isGki = hasGkiTag && major >= 5

        val gkiBranch = when {
            androidVer != null && major > 0 -> "android$androidVer-$major.$minor"
            major > 0 -> "$major.$minor"
            else -> ""
        }

        return KernelVersionInfo(
            raw = raw,
            major = major,
            minor = minor,
            patch = patch,
            isGki = isGki,
            gkiBranch = gkiBranch,
        )
    }

    /**
     * Evaluate and return ONLY specifically matched temporary-root projects for this device.
     * Unrelated permanent-root suites, non-root bridges, and incompatible projects are excluded.
     */
    fun evaluateProjects(
        brand: String,
        model: String,
        device: String,
        soc: String,
        kernel: KernelVersionInfo,
        abi: String,
        sdkInt: Int,
        securityPatch: String,
        pageSizeKb: Int = 4,
        bootloaderUnlocked: Boolean,
        rootActive: Boolean,
    ): List<RootEcosystemProject> {
        val routes = TempRootCatalog.detectEligibleRoutes(
            kernel = kernel,
            abi = abi,
            soc = soc,
            securityPatch = securityPatch,
            bootloaderUnlocked = bootloaderUnlocked,
        )
        val isArm64 = abi.contains("arm64", ignoreCase = true) ||
            abi.contains("aarch64", ignoreCase = true)
        val brandLower = brand.trim().lowercase()
        val modelLower = model.trim().lowercase()
        val deviceLower = device.trim().lowercase()
        val socLower = soc.trim().lowercase()

        val ctx = DeviceMatchContext(
            brandLower = brandLower,
            modelLower = modelLower,
            deviceLower = deviceLower,
            socLower = socLower,
            combinedIdentity = "$brandLower $modelLower $deviceLower $socLower",
            abi = abi,
            isArm64 = isArm64,
            sdkInt = sdkInt,
            securityPatch = securityPatch,
            kernel = kernel,
            pageSizeKb = pageSizeKb,
            bootloaderUnlocked = bootloaderUnlocked,
            rootActive = rootActive,
            routes = routes,
        )
        return TempRootCatalog.matchProjects(ctx)
    }

    /**
     * Build a structured AI Assistant prompt pre-filled with the exact device fingerprint
     * and the specific matched temporary-root project + upstream support table URL.
     */
    fun buildAiAssistantPrompt(
        report: DeviceKernelReport,
        project: RootEcosystemProject,
        isZh: Boolean,
    ): String {
        val fingerprintBlock = buildFingerprintSection(report, isZh)
        return if (isZh) {
            """
请作为 Android 内核与临时 Root 兼容性顾问，基于以下实测设备指纹与匹配到的具体临时 Root 项目，协助我完成兼容性核验与合规可控的环境接入（仅限本人拥有设备，且以重启可还原的临时方案为准）：

$fingerprintBlock

### 已匹配的临时 Root 项目
- 项目名称: ${project.name}
- 匹配精度: ${matchLevelLabel(project.matchLevel, isZh = true)}
- 通道 / 方式: ${project.routeLabel} (${project.transportLabelZh})
- 项目仓库: ${project.repoUrl}
- 上游支持表: ${project.supportTableUrl}
- 匹配依据: ${project.reasonZh}

### 请按以下步骤协助我
1. **精确版本核对（最关键）**：先对照 `${project.name}` 的上游支持表（${project.supportTableUrl}），严格核对本机的精确型号 `${report.model}` (`${report.device}`)、系统版本 `${report.buildDisplayId}`、页大小 `${report.pageSizeKb} KB` 以及完整 `uname -r`（`${report.kernel.raw}`）。如果未明确列入或内核已被厂商反向合入补丁，请明确提示停止尝试，避免触发 Kernel Panic。
2. **前置条件与官方操作流程**：确认兼容后，依据项目官方文档说明完整准备步骤（备份重要数据、是否需要 Shizuku/无线 ADB、应搭配哪个 KernelSU 管理器或 KMI `.ko`、以及失败回退/重启恢复说明；切勿在未解锁 BL 的设备上执行刷写 boot 分区操作）。
3. **OpenMinis Root 沙盒热接管验证**：临时 Root 生效后，指导我如何通过 OpenMinis `TempRootBridge`（自定义 `su`/`ksud` 路径或本地 Unix Socket）热接管沙盒，并执行 `android-root-cli status`、`id` 与宿主机挂载检查（`/host`、`/data`、`/system`）。
            """.trimIndent()
        } else {
            """
Please act as an Android kernel and temporary-root compatibility advisor using the measured device fingerprint and matched project below (for a device I own, focusing on non-persistent reboot-cleared workflows):

$fingerprintBlock

### Matched Temporary-Root Project
- Project: ${project.name}
- Match Precision: ${matchLevelLabel(project.matchLevel, isZh = false)}
- Route / Transport: ${project.routeLabel} (${project.transportLabelEn})
- Repository: ${project.repoUrl}
- Upstream Support Table: ${project.supportTableUrl}
- Match Rationale: ${project.reasonEn}

### Requested Step-by-Step Guidance
1. **Strict Build & Kernel Verification**: Cross-check exact model `${report.model}` (`${report.device}`), build `${report.buildDisplayId}`, page size `${report.pageSizeKb} KB`, and full `uname -r` (`${report.kernel.raw}`) against `${project.name}`'s live upstream support table (${project.supportTableUrl}). Stop and warn clearly if the exact build is unlisted or already patched by the vendor.
2. **Prerequisites & Official Workflow**: If confirmed compatible, outline the official repo prerequisites (data backup, Shizuku/ADB transport if required, exact KernelSU manager / KMI `.ko` pairing, and safe reboot recovery; never flash boot partitions on a locked bootloader).
3. **OpenMinis Root Sandbox Takeover Check**: Once temporary root is active, guide me to attach via OpenMinis `TempRootBridge` (custom `su`/`ksud` or local Unix socket) and verify `android-root-cli status`, `id`, and host mounts (`/host`, `/data`, `/system`).
            """.trimIndent()
        }
    }

    /**
     * Build a targeted AI lookup prompt when no local catalog entry strictly matched the device.
     */
    fun buildAiSearchPrompt(
        report: DeviceKernelReport,
        isZh: Boolean,
    ): String {
        val fingerprintBlock = buildFingerprintSection(report, isZh)
        return if (isZh) {
            """
当前 OpenMinis 本地临时 Root 规则库中**没有精确匹配到**我这台设备的临时 Root 项目。请基于以下实测设备指纹，帮我检索社区最新动态与上游支持表（如 $UPSTREAM_TRACKER_URL ）：

$fingerprintBlock

### 请帮我确认
1. **内核与补丁窗口评估**：结合完整 `uname -r`（`${report.kernel.raw}`）、页大小 `${report.pageSizeKb} KB`、安全补丁 `${report.securityPatch}` 与 Bootloader 状态，判断当前系统是否已超出已知临时 Root 窗口，或存在社区新增的机型适配仓库。
2. **明确结论与可行备选**：如果有精确匹配的开源临时 Root 项目，请给出仓库链接与具体核对条件；如果当前固件确实无可用方案，请直接说明原因，并评估是否需要等待官方解锁/其他合规调试方案（如 Shizuku 无线调试）。
            """.trimIndent()
        } else {
            """
OpenMinis's local temporary-root catalog found **no exact match** for this device. Please inspect the measured fingerprint below and check upstream trackers (such as $UPSTREAM_TRACKER_URL ) for newly added compatibility:

$fingerprintBlock

### Please Help Verify
1. **Kernel & Patch Window Assessment**: Evaluate full `uname -r` (`${report.kernel.raw}`), `${report.pageSizeKb} KB` page size, SPL `${report.securityPatch}`, and Bootloader state to determine whether this build is already patched past known temporary-root windows or has a newly published device port.
2. **Clear Recommendation**: If an exact open-source temporary-root project exists, share the repository URL and exact build prerequisites; otherwise state clearly that no verified temp-root applies and suggest compliant alternatives (e.g. Shizuku wireless debugging or authorized unlock).
            """.trimIndent()
        }
    }

    /**
     * Collect live Android hardware, kernel, build, page size, Bootloader, SELinux, and
     * strictly matched temporary-root projects. Safe on [kotlinx.coroutines.Dispatchers.IO].
     */
    fun collect(context: Context): DeviceKernelReport {
        val brand = safePropFallback(Build.BRAND, "unknown")
        val model = safePropFallback(Build.MODEL, "unknown")
        val device = safePropFallback(Build.DEVICE, "unknown")
        val buildDisplayId = safePropFallback(
            Build.DISPLAY?.takeIf { it.isNotBlank() } ?: getProp("ro.build.display.id"),
            "unknown",
        )

        val socFromBuild = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { Build.SOC_MODEL }.getOrNull().orEmpty().trim()
        } else {
            ""
        }
        val soc = listOf(
            socFromBuild.takeUnless { it.equals("unknown", ignoreCase = true) }.orEmpty(),
            getProp("ro.board.platform"),
            getProp("ro.hardware"),
            Build.HARDWARE.orEmpty(),
        ).firstOrNull { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) } ?: "unknown"

        val abi = runCatching { Build.SUPPORTED_ABIS.firstOrNull() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "unknown"
        val androidRelease = safePropFallback(Build.VERSION.RELEASE, "unknown")
        val sdkInt = Build.VERSION.SDK_INT
        val securityPatch = Build.VERSION.SECURITY_PATCH
            ?.takeIf { it.isNotBlank() }
            ?: getProp("ro.build.version.security_patch").ifBlank { "unknown" }
        val pageSizeKb = detectPageSizeKb()

        val unameR = runCatching { Os.uname().release }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: readProcVersionRelease()
        val kernel = parseKernelVersion(unameR)

        val verifiedBootState = getProp("ro.boot.verifiedbootstate").ifBlank { "unknown" }
        val flashLocked = getProp("ro.boot.flash.locked").ifBlank { "unknown" }
        val selinuxMode = detectSelinuxMode()

        val rootSnapshot = RootSandboxManager.snapshot.value
        val shizukuReady = runCatching { ShizukuManager.isReady() }.getOrDefault(false)
        val suiDetected = runCatching { ShizukuManager.isSui() }.getOrDefault(false)

        val isUnlocked = verifiedBootState.equals("orange", ignoreCase = true) || flashLocked == "0"
        val eligibleRoutes = TempRootCatalog.detectEligibleRoutes(
            kernel = kernel,
            abi = abi,
            soc = soc,
            securityPatch = securityPatch,
            bootloaderUnlocked = isUnlocked,
        )
        val matchedProjects = evaluateProjects(
            brand = brand,
            model = model,
            device = device,
            soc = soc,
            kernel = kernel,
            abi = abi,
            sdkInt = sdkInt,
            securityPatch = securityPatch,
            pageSizeKb = pageSizeKb,
            bootloaderUnlocked = isUnlocked,
            rootActive = rootSnapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT,
        )

        context.applicationContext

        return DeviceKernelReport(
            brand = brand,
            model = model,
            device = device,
            soc = soc,
            abi = abi,
            androidRelease = androidRelease,
            sdkInt = sdkInt,
            buildDisplayId = buildDisplayId,
            securityPatch = securityPatch,
            pageSizeKb = pageSizeKb,
            kernel = kernel,
            verifiedBootState = verifiedBootState,
            flashLocked = flashLocked,
            selinuxMode = selinuxMode,
            rootSnapshot = rootSnapshot,
            shizukuReady = shizukuReady,
            suiDetected = suiDetected,
            eligibleRoutes = eligibleRoutes,
            matchedProjects = matchedProjects,
        )
    }

    private fun buildFingerprintSection(report: DeviceKernelReport, isZh: Boolean): String {
        val gkiSummary = if (report.kernel.isGki) {
            "GKI (${report.kernel.gkiBranch.ifBlank { "${report.kernel.major}.${report.kernel.minor}" }})"
        } else {
            val ver = report.kernel.gkiBranch.ifBlank { "${report.kernel.major}.${report.kernel.minor}" }
            if (isZh) "非 GKI ($ver)" else "Non-GKI ($ver)"
        }
        val blSummary = if (report.isBootloaderUnlocked) {
            if (isZh) {
                "已解锁 (verified=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            } else {
                "Unlocked (verified=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            }
        } else {
            if (isZh) {
                "未解锁/未知 (verified=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            } else {
                "Locked/Unknown (verified=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            }
        }
        val routesSummary = if (report.eligibleRoutes.isEmpty()) {
            if (isZh) "无命中已知临时 Root 内核窗口" else "None (no known temp-root kernel window hit)"
        } else {
            report.eligibleRoutes.joinToString(", ") { it.shortLabel }
        }
        val sandboxSummary = buildString {
            append(report.rootSnapshot.status.name)
            if (report.rootSnapshot.providerName.isNotBlank()) {
                append(" / ${report.rootSnapshot.providerName}")
            }
            if (report.shizukuReady) {
                append(if (report.suiDetected) " / Sui Ready" else " / Shizuku Ready")
            }
        }

        return if (isZh) {
            """
### 设备与内核体检指纹
- 品牌 / 型号 / 代号: ${report.brand} / ${report.model} (${report.device})
- SoC / ABI / 页大小: ${report.soc} / ${report.abi} / ${report.pageSizeKb} KB
- Android 版本 / Build ID: Android ${report.androidRelease} (API ${report.sdkInt}) · `${report.buildDisplayId}`
- 安全补丁日期: ${report.securityPatch}
- 完整内核版本 (`uname -r`): `${report.kernel.raw}`
- GKI / KMI 判定: $gkiSummary
- 命中内核窗口: $routesSummary
- Bootloader 状态: $blSummary
- SELinux 模式: ${report.selinuxMode}
- 当前 OpenMinis 沙盒状态: $sandboxSummary
            """.trimIndent()
        } else {
            """
### Device & Kernel Diagnostics Fingerprint
- Brand / Model / Device: ${report.brand} / ${report.model} (${report.device})
- SoC / ABI / Page Size: ${report.soc} / ${report.abi} / ${report.pageSizeKb} KB
- Android / Build ID: Android ${report.androidRelease} (API ${report.sdkInt}) · `${report.buildDisplayId}`
- Security Patch: ${report.securityPatch}
- Full Kernel (`uname -r`): `${report.kernel.raw}`
- GKI / KMI: $gkiSummary
- Matched Kernel Windows: $routesSummary
- Bootloader State: $blSummary
- SELinux Mode: ${report.selinuxMode}
- Current OpenMinis Sandbox: $sandboxSummary
            """.trimIndent()
        }
    }

    private fun matchLevelLabel(level: CompatibilityMatchLevel, isZh: Boolean): String = when (level) {
        CompatibilityMatchLevel.EXACT_DEVICE -> if (isZh) "机型精确匹配" else "Exact Device Match"
        CompatibilityMatchLevel.BRAND_KERNEL -> if (isZh) "品牌 + 内核匹配" else "Brand + Kernel Match"
        CompatibilityMatchLevel.TETHERED_TEMP_BOOT -> if (isZh) "BL 已解锁临时引导" else "Unlocked BL Temp-Boot"
        CompatibilityMatchLevel.KERNEL_GENERIC -> if (isZh) "通用内核窗口匹配" else "Generic Kernel Match"
    }

    private fun detectPageSizeKb(): Int {
        val bytes = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
        return if (bytes >= 1024L) (bytes / 1024L).toInt() else 4
    }

    private fun safePropFallback(value: String?, fallback: String): String =
        value?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

    private fun getProp(key: String): String {
        val result = runProcessWithTimeout(
            command = listOf("/system/bin/getprop", key),
            timeoutMs = PROP_TIMEOUT_MS,
        )
        return if (result.ok) result.stdout.trim() else ""
    }

    private fun readProcVersionRelease(): String {
        val text = runCatching { File("/proc/version").readText() }.getOrNull()?.trim().orEmpty()
        if (text.isEmpty()) return ""
        return PROC_VERSION_RELEASE_REGEX.find(text)?.groupValues?.getOrNull(1) ?: text
    }

    private fun detectSelinuxMode(): String {
        val sysEnforce = runCatching { File("/sys/fs/selinux/enforce").readText().trim() }.getOrNull()
        when (sysEnforce) {
            "1" -> return "Enforcing"
            "0" -> return "Permissive"
        }
        val cmdRes = runProcessWithTimeout(
            command = listOf("/system/bin/getenforce"),
            timeoutMs = PROP_TIMEOUT_MS,
        )
        if (cmdRes.ok) {
            val out = cmdRes.stdout.trim()
            if (out.isNotEmpty()) return out
        }
        return "Unknown"
    }
}
