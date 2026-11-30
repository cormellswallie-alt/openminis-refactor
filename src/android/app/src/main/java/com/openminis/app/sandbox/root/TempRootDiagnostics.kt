package com.openminis.app.sandbox.root

import android.content.Context
import android.os.Build
import android.system.Os
import com.openminis.app.offload.ShizukuManager
import java.io.File

/**
 * Compatibility match tier for an open-source root or privileged bridge project
 * evaluated against a device's kernel, ABI, Android version, and Bootloader state.
 */
enum class CompatibilityMatchLevel {
    RECOMMENDED,
    COMPATIBLE,
    CONDITIONAL,
    INFO_ONLY,
}

/**
 * Functional category of an open-source root ecosystem project.
 */
enum class ProjectCategory {
    KERNEL_ROOT,
    TETHERED_TEMP_BOOT,
    ROOTLESS_BRIDGE,
    ECOSYSTEM_DOCS,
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
 * Official open-source root / bridge project matched against the current device.
 */
data class RootEcosystemProject(
    val id: String,
    val name: String,
    val category: ProjectCategory,
    val matchLevel: CompatibilityMatchLevel,
    val repoUrl: String,
    val summaryZh: String,
    val summaryEn: String,
    val reasonZh: String,
    val reasonEn: String,
)

/**
 * Device hardware, kernel, Bootloader, SELinux, and sandbox diagnostics snapshot.
 */
data class DeviceKernelReport(
    val brand: String,
    val model: String,
    val device: String,
    val soc: String,
    val abi: String,
    val androidRelease: String,
    val sdkInt: Int,
    val securityPatch: String,
    val kernel: KernelVersionInfo,
    val verifiedBootState: String,
    val flashLocked: String,
    val selinuxMode: String,
    val rootSnapshot: RootSandboxSnapshot,
    val shizukuReady: Boolean,
    val suiDetected: Boolean,
    val matchedProjects: List<RootEcosystemProject>,
) {
    val isBootloaderUnlocked: Boolean
        get() = verifiedBootState.equals("orange", ignoreCase = true) || flashLocked == "0"
}

/**
 * Device Kernel & Compatibility Diagnostics engine.
 *
 * Pure JVM-testable helpers ([parseKernelVersion], [evaluateProjects], [buildAiAssistantPrompt])
 * are decoupled from Android runtime APIs so they can be verified directly in host unit tests.
 */
object TempRootDiagnostics {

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
     * Match and rank official open-source root / privileged-bridge projects for the
     * observed kernel version, ABI, Android SDK level, Bootloader state, and live root status.
     */
    fun evaluateProjects(
        kernel: KernelVersionInfo,
        abi: String,
        sdkInt: Int,
        bootloaderUnlocked: Boolean,
        rootActive: Boolean,
        shizukuReady: Boolean,
    ): List<RootEcosystemProject> {
        val isArm64 = abi.contains("arm64", ignoreCase = true) ||
            abi.contains("aarch64", ignoreCase = true)
        val kv = kernel.majorMinorCode
        val kernelLabel = kernel.gkiBranch.ifBlank {
            if (kernel.major > 0) "${kernel.major}.${kernel.minor}" else "unknown"
        }

        val projects = mutableListOf<RootEcosystemProject>()

        // 1. KernelSU-Next
        val ksuNextLevel: CompatibilityMatchLevel
        val ksuNextReasonZh: String
        val ksuNextReasonEn: String
        when {
            isArm64 && kernel.isGki && kv in 510..612 -> {
                ksuNextLevel = if (bootloaderUnlocked || rootActive) {
                    CompatibilityMatchLevel.RECOMMENDED
                } else {
                    CompatibilityMatchLevel.CONDITIONAL
                }
                if (bootloaderUnlocked || rootActive) {
                    ksuNextReasonZh = "检测到 ARM64 GKI 内核 ($kernelLabel)，直接支持官方 LKM/GKI 模式及 KMI 匹配。"
                    ksuNextReasonEn = "ARM64 GKI kernel ($kernelLabel) matches official LKM/GKI KMI requirements."
                } else {
                    ksuNextReasonZh = "内核 $kernelLabel 符合 GKI 5.10–6.12 规范，但需先解锁 Bootloader 才可加载 LKM/GKI 镜像。"
                    ksuNextReasonEn = "Kernel $kernelLabel fits GKI 5.10–6.12, but an unlocked Bootloader is required to boot/load LKM."
                }
            }
            isArm64 && !kernel.isGki && kv in 414..504 -> {
                ksuNextLevel = CompatibilityMatchLevel.CONDITIONAL
                ksuNextReasonZh = "当前为非 GKI 内核 ($kernelLabel，4.14–5.4 区间)，需对照源码手动集成并自行编译内核。"
                ksuNextReasonEn = "Non-GKI kernel ($kernelLabel, 4.14–5.4) requires manual kernel source integration and rebuild."
            }
            else -> {
                ksuNextLevel = CompatibilityMatchLevel.INFO_ONLY
                ksuNextReasonZh = "当前 ABI ($abi) 或内核版本 ($kernelLabel) 不在标准 GKI 5.10–6.12 支持范围，请查阅仓库文档。"
                ksuNextReasonEn = "ABI ($abi) or kernel ($kernelLabel) is outside standard GKI 5.10–6.12 targets; see repo docs."
            }
        }
        projects += RootEcosystemProject(
            id = "kernelsu_next",
            name = "KernelSU-Next",
            category = ProjectCategory.KERNEL_ROOT,
            matchLevel = ksuNextLevel,
            repoUrl = "https://github.com/KernelSU-Next/KernelSU-Next",
            summaryZh = "社区维护的内核级 Root 方案，支持 GKI LKM 与非 GKI 内核集成。",
            summaryEn = "Community-maintained kernel-based root supporting GKI LKM and non-GKI integration.",
            reasonZh = ksuNextReasonZh,
            reasonEn = ksuNextReasonEn,
        )

        // 2. KernelSU (Official)
        val ksuLevel: CompatibilityMatchLevel
        val ksuReasonZh: String
        val ksuReasonEn: String
        when {
            isArm64 && kernel.isGki && kv >= 510 -> {
                ksuLevel = if (bootloaderUnlocked || rootActive) {
                    CompatibilityMatchLevel.RECOMMENDED
                } else {
                    CompatibilityMatchLevel.COMPATIBLE
                }
                ksuReasonZh = if (bootloaderUnlocked || rootActive) {
                    "ARM64 GKI 5.10+ ($kernelLabel) 官方支持，可直接匹配对应 KMI 的 GKI/LKM 发行版。"
                } else {
                    "内核 ($kernelLabel) 属于 GKI 5.10+ 官方支持范围；解锁 Bootloader 后可使用 LKM/GKI 方案。"
                }
                ksuReasonEn = if (bootloaderUnlocked || rootActive) {
                    "Officially supported ARM64 GKI 5.10+ ($kernelLabel) with matching KMI LKM/GKI releases."
                } else {
                    "Kernel ($kernelLabel) falls within official GKI 5.10+ support once Bootloader is unlocked."
                }
            }
            else -> {
                ksuLevel = CompatibilityMatchLevel.INFO_ONLY
                ksuReasonZh = "官方 KernelSU 主线面向 GKI 5.10+ (ARM64)，当前内核为 $kernelLabel。"
                ksuReasonEn = "Official KernelSU targets GKI 5.10+ (ARM64); detected kernel is $kernelLabel."
            }
        }
        projects += RootEcosystemProject(
            id = "kernelsu",
            name = "KernelSU",
            category = ProjectCategory.KERNEL_ROOT,
            matchLevel = ksuLevel,
            repoUrl = "https://github.com/tiann/KernelSU",
            summaryZh = "官方 Android 内核态 Root 解决方案，提供基于 KMI 的 LKM 动态加载。",
            summaryEn = "Official kernel-based root solution for Android GKI devices with KMI LKM loading.",
            reasonZh = ksuReasonZh,
            reasonEn = ksuReasonEn,
        )

        // 3. APatch
        val apatchLevel: CompatibilityMatchLevel
        val apatchReasonZh: String
        val apatchReasonEn: String
        when {
            isArm64 && kv in 318..612 -> {
                apatchLevel = if (bootloaderUnlocked || rootActive) {
                    CompatibilityMatchLevel.COMPATIBLE
                } else {
                    CompatibilityMatchLevel.CONDITIONAL
                }
                apatchReasonZh = if (bootloaderUnlocked || rootActive) {
                    "ARM64 内核 ($kernelLabel) 位于 3.18–6.12 兼容区间，支持通过 KernelPatch/KPM 修补原厂 boot 镜像。"
                } else {
                    "ARM64 内核 ($kernelLabel) 在 3.18–6.12 范围内，但引导修补后的 boot 镜像需要先解锁 Bootloader。"
                }
                apatchReasonEn = if (bootloaderUnlocked || rootActive) {
                    "ARM64 kernel ($kernelLabel) is within 3.18–6.12 for KernelPatch/KPM boot image patching."
                } else {
                    "ARM64 kernel ($kernelLabel) is in 3.18–6.12 range, but booting a patched image requires unlocked BL."
                }
            }
            else -> {
                apatchLevel = CompatibilityMatchLevel.INFO_ONLY
                apatchReasonZh = "APatch 要求 ARM64 架构及 3.18–6.12 内核，当前环境为 $abi / $kernelLabel。"
                apatchReasonEn = "APatch requires ARM64 with Linux 3.18–6.12; detected $abi / $kernelLabel."
            }
        }
        projects += RootEcosystemProject(
            id = "apatch",
            name = "APatch",
            category = ProjectCategory.KERNEL_ROOT,
            matchLevel = apatchLevel,
            repoUrl = "https://github.com/bmax121/APatch",
            summaryZh = "基于 KernelPatch 的内核级 Root 与 KPM 模块框架，兼容 GKI 与部分非 GKI 设备。",
            summaryEn = "KernelPatch-based kernel root and KPM framework supporting GKI and legacy ARM64 kernels.",
            reasonZh = apatchReasonZh,
            reasonEn = apatchReasonEn,
        )

        // 4. Magisk (Fastboot Tethered Temp-Boot)
        val magiskLevel: CompatibilityMatchLevel
        val magiskReasonZh: String
        val magiskReasonEn: String
        if (bootloaderUnlocked) {
            magiskLevel = CompatibilityMatchLevel.RECOMMENDED
            magiskReasonZh = "Bootloader 已解锁，可通过 `fastboot boot` 临时从内存引导 Magisk 修补镜像（重启即还原，不改写分区）。"
            magiskReasonEn = "Bootloader is unlocked; supports tethered `fastboot boot` RAM temp-boot without flashing partitions."
        } else {
            magiskLevel = CompatibilityMatchLevel.CONDITIONAL
            magiskReasonZh = "检测到 Bootloader 未解锁；`fastboot boot` 临时内存引导需要设备先处于官方已解锁状态。"
            magiskReasonEn = "Bootloader appears locked; tethered `fastboot boot` temporary boot requires an unlocked Bootloader."
        }
        projects += RootEcosystemProject(
            id = "magisk_temp_boot",
            name = "Magisk (Fastboot 临时引导 / Tethered Temp-Boot)",
            category = ProjectCategory.TETHERED_TEMP_BOOT,
            matchLevel = magiskLevel,
            repoUrl = "https://github.com/topjohnwu/Magisk",
            summaryZh = "经典用户态/Ramdisk Root 方案，配合 `fastboot boot` 可实现重启即失效的临时 Root。",
            summaryEn = "Standard ramdisk root suite; pair with `fastboot boot` for non-persistent tethered temp-root.",
            reasonZh = magiskReasonZh,
            reasonEn = magiskReasonEn,
        )

        // 5. Shizuku & Sui
        val shizukuLevel: CompatibilityMatchLevel
        val shizukuReasonZh: String
        val shizukuReasonEn: String
        when {
            !bootloaderUnlocked && !rootActive -> {
                shizukuLevel = CompatibilityMatchLevel.RECOMMENDED
                shizukuReasonZh = "当前未解锁 Bootloader 且无 Root；推荐优先通过 Shizuku 无线 ADB 桥接安全获取高权限系统 API（无需解锁）。"
                shizukuReasonEn = "Bootloader is locked and device is non-root; Shizuku wireless ADB is the recommended rootless bridge."
            }
            shizukuReady -> {
                shizukuLevel = CompatibilityMatchLevel.COMPATIBLE
                shizukuReasonZh = "Shizuku 已就绪，可直接与 OpenMinis 协同；若设备已 Root，可搭配 Sui 模块提供统一通道。"
                shizukuReasonEn = "Shizuku is active and ready; pair with Sui if root is enabled for unified privileged access."
            }
            else -> {
                shizukuLevel = CompatibilityMatchLevel.COMPATIBLE
                shizukuReasonZh = "兼容 Android API $sdkInt，可作为无线 ADB 免 Root 备选桥接或配合 Sui 使用。"
                shizukuReasonEn = "Compatible with Android API $sdkInt as a wireless ADB rootless bridge or via Sui."
            }
        }
        projects += RootEcosystemProject(
            id = "shizuku_sui",
            name = "Shizuku & Sui",
            category = ProjectCategory.ROOTLESS_BRIDGE,
            matchLevel = shizukuLevel,
            repoUrl = "https://github.com/RikkaApps/Shizuku",
            summaryZh = "通过无线 ADB 或 Sui 模块向应用提供受控系统权限桥接，免解锁亦可工作。",
            summaryEn = "Provides controlled system API access via wireless ADB (no unlock) or Sui root module.",
            reasonZh = shizukuReasonZh,
            reasonEn = shizukuReasonEn,
        )

        // 6. Awesome Android Root (Compatibility Reference Directory)
        projects += RootEcosystemProject(
            id = "awesome_android_root",
            name = "Awesome Android Root (设备兼容性目录)",
            category = ProjectCategory.ECOSYSTEM_DOCS,
            matchLevel = CompatibilityMatchLevel.INFO_ONLY,
            repoUrl = "https://github.com/fynks/awesome-android-root",
            summaryZh = "开源 Android Root 生态索引、模块目录与官方文档聚合参考。",
            summaryEn = "Curated index of open-source Android root projects, modules, and official documentation.",
            reasonZh = "用于检索设备对应的官方开源生态文档、管理器与模块兼容性信息。",
            reasonEn = "Community reference directory for official root documentation, managers, and compatibility guides.",
        )

        return projects.sortedBy { it.matchLevel.ordinal }
    }

    /**
     * Build a structured, safety-compliant AI Assistant diagnostic prompt containing
     * the device fingerprint, target open-source project details, and verification steps.
     */
    fun buildAiAssistantPrompt(
        report: DeviceKernelReport,
        project: RootEcosystemProject,
        isZh: Boolean,
    ): String {
        val gkiSummary = if (report.kernel.isGki) {
            "GKI (${report.kernel.gkiBranch.ifBlank { "${report.kernel.major}.${report.kernel.minor}" }})"
        } else {
            val ver = report.kernel.gkiBranch.ifBlank { "${report.kernel.major}.${report.kernel.minor}" }
            if (isZh) "非 GKI ($ver)" else "Non-GKI ($ver)"
        }
        val blSummary = if (report.isBootloaderUnlocked) {
            if (isZh) {
                "已解锁 (verifiedBootState=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            } else {
                "Unlocked (verifiedBootState=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            }
        } else {
            if (isZh) {
                "未解锁/未知 (verifiedBootState=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            } else {
                "Locked/Unknown (verifiedBootState=${report.verifiedBootState}, flashLocked=${report.flashLocked})"
            }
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
请作为 Android 内核与开源 Root 生态顾问，基于以下实测设备诊断信息协助我评估并完成合法、可控的环境配置：

### 设备与内核体检指纹
- 品牌 / 型号 / 代号: ${report.brand} / ${report.model} (${report.device})
- SoC / ABI: ${report.soc} / ${report.abi}
- Android 版本 / API: Android ${report.androidRelease} (API ${report.sdkInt})
- 安全补丁日期: ${report.securityPatch}
- 内核版本 (`uname -r`): `${report.kernel.raw}`
- GKI / KMI 判定: $gkiSummary
- Bootloader 状态: $blSummary
- SELinux 模式: ${report.selinuxMode}
- 当前 OpenMinis 沙盒状态: $sandboxSummary

### 目标开源项目
- 项目名称: ${project.name}
- 官方仓库: ${project.repoUrl}
- 匹配评级: ${project.matchLevel.name}
- 评估依据: ${project.reasonZh}

### 请按以下步骤协助我
1. **内核与 KMI 兼容性核对**：对照 `${project.name}` 的官方文档（${project.repoUrl}），核验当前 `uname -r`（`${report.kernel.raw}`）、GKI/KMI 分支与 Bootloader 状态是否满足前提条件及注意事项。
2. **分步操作指南**：在遵循官方开源文档和设备已授权状态的前提下，给出清晰的准备与操作步骤（如确认官方原厂 `init_boot`/`boot` 镜像、KMI LKM/KPM 准备、通过 `fastboot boot` 进行临时内存引导，或在未解锁情况下配置 Shizuku 无线 ADB 桥接）。
3. **OpenMinis 沙盒接管验收**：当我在设备端配置好 Root 通道或通过 OpenMinis TempRootBridge 连接外部 `su` / 本地 Unix Socket 后，请指导我执行并验证 `android-root-cli status`、`id` 以及宿主机挂载点（`/host`、`/data`、`/system`），确认 Root 沙盒热接管正常。
            """.trimIndent()
        } else {
            """
Please act as an Android kernel and open-source root ecosystem advisor using the measured device diagnostics below to help me review compatibility and configure an authorized workflow:

### Device & Kernel Diagnostics Fingerprint
- Brand / Model / Device: ${report.brand} / ${report.model} (${report.device})
- SoC / ABI: ${report.soc} / ${report.abi}
- Android / API: Android ${report.androidRelease} (API ${report.sdkInt})
- Security Patch: ${report.securityPatch}
- Kernel (`uname -r`): `${report.kernel.raw}`
- GKI / KMI: $gkiSummary
- Bootloader State: $blSummary
- SELinux Mode: ${report.selinuxMode}
- Current OpenMinis Sandbox: $sandboxSummary

### Target Open-Source Project
- Project: ${project.name}
- Official Repo: ${project.repoUrl}
- Match Tier: ${project.matchLevel.name}
- Match Reason: ${project.reasonEn}

### Requested Step-by-Step Guidance
1. **Kernel & KMI Compatibility Check**: Cross-check this exact `uname -r` (`${report.kernel.raw}`), GKI/KMI branch, security patch, and Bootloader state against the official documentation of `${project.name}` (${project.repoUrl}).
2. **Authorized Setup Walkthrough**: Provide clear, official-doc-aligned steps appropriate for this device state (such as matching stock `boot`/`init_boot` images, LKM or KPM preparation, tethered `fastboot boot` temporary RAM boot on unlocked devices, or Shizuku wireless ADB pairing when the Bootloader is locked).
3. **OpenMinis Sandbox Takeover Verification**: Once my root channel is active (or connected via OpenMinis TempRootBridge custom `su` / local Unix socket), guide me to verify OpenMinis Root Sandbox takeover using `android-root-cli status`, `id`, and host mount checks (`/host`, `/data`, `/system`).
            """.trimIndent()
        }
    }

    /**
     * Collect live Android hardware, kernel, Bootloader, SELinux, and sandbox diagnostics.
     * Safe to run on [kotlinx.coroutines.Dispatchers.IO]; never throws.
     */
    fun collect(context: Context): DeviceKernelReport {
        val brand = safePropFallback(Build.BRAND, "unknown")
        val model = safePropFallback(Build.MODEL, "unknown")
        val device = safePropFallback(Build.DEVICE, "unknown")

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

        val unameR = runCatching { Os.uname().release }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: readProcVersionRelease()
        val kernel = parseKernelVersion(unameR)

        val verifiedBootState = getProp("ro.boot.verifiedbootstate").ifBlank { "unknown" }
        val flashLocked = getProp("ro.boot.flash.locked").ifBlank { "unknown" }
        val selinuxMode = detectSelinuxMode()

        // Ensure application context is bound when reading sandbox status
        val rootSnapshot = RootSandboxManager.snapshot.value
        val shizukuReady = runCatching { ShizukuManager.isReady() }.getOrDefault(false)
        val suiDetected = runCatching { ShizukuManager.isSui() }.getOrDefault(false)

        val isUnlocked = verifiedBootState.equals("orange", ignoreCase = true) || flashLocked == "0"
        val matchedProjects = evaluateProjects(
            kernel = kernel,
            abi = abi,
            sdkInt = sdkInt,
            bootloaderUnlocked = isUnlocked,
            rootActive = rootSnapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT,
            shizukuReady = shizukuReady,
        )

        // Touch context minimally to prevent unused-parameter warnings while staying side-effect free.
        context.applicationContext

        return DeviceKernelReport(
            brand = brand,
            model = model,
            device = device,
            soc = soc,
            abi = abi,
            androidRelease = androidRelease,
            sdkInt = sdkInt,
            securityPatch = securityPatch,
            kernel = kernel,
            verifiedBootState = verifiedBootState,
            flashLocked = flashLocked,
            selinuxMode = selinuxMode,
            rootSnapshot = rootSnapshot,
            shizukuReady = shizukuReady,
            suiDetected = suiDetected,
            matchedProjects = matchedProjects,
        )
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
