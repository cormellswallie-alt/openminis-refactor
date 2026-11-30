package com.openminis.app.sandbox.root

/**
 * Mode-aware system prompt fragments that automatically adapt the agent's
 * environment description, tool guidance, and runtime rules when OpenMinis
 * switches from Standard PRoot Sandbox to Real Root Sandbox (`uid=0`).
 *
 * Keeping all prompt-switching logic here ensures zero contradictions between
 * the base prompt (identity, shell_execute, file tools, networking) and the
 * Root Sandbox capability section, while keeping Standard PRoot mode
 * byte-identical to upstream.
 */
object RootSandboxPromptBuilder {

    fun isRootActive(snapshot: RootSandboxSnapshot): Boolean =
        snapshot.status == SandboxRuntimeStatus.ACTIVE_ROOT

    /** Environment clause embedded inside [com.openminis.app.agent.SystemPromptBuilder.identitySection]. */
    fun identityEnvironmentPhrase(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "Root-privileged Alpine Linux chroot with real uid=0 & full Android host access, aarch64"
        } else {
            "Alpine Linux via PRoot, aarch64"
        }

    /** Environment clause embedded inside [com.openminis.app.agent.jobs.HelperRunner.identitySection]. */
    fun helperEnvironmentPhrase(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "Root-privileged Alpine Linux chroot, real uid=0, full Android host access, aarch64"
        } else {
            "Alpine Linux, aarch64"
        }

    /** Opening description for the `shell_execute` tool bullet. */
    fun shellExecuteIntro(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "Run any shell command with REAL root (uid=0) inside an isolated Alpine Linux chroot (native speed, no PRoot ptrace overhead) with full Android host filesystem mounts (/host, /system, /vendor, /product, /data, /sdcard, /proc, /sys, /dev) and real Linux capabilities (CAP_NET_RAW, CAP_NET_ADMIN, CAP_DAC_OVERRIDE, CAP_SYS_ADMIN)."
        } else {
            "Run any shell command. Each invocation runs in Alpine Linux with stdout/stderr captured and a persistent filesystem."
        }

    /** Extra scope suffix for JVM file tools (`file_read`, `file_write`, `file_edit`). */
    fun fileToolsRootScopeSuffix(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            " In Root Sandbox mode, Android host & system paths (/system, /vendor, /product, /data, /sdcard, /proc, /sys, /host/...) are automatically bridged with uid=0 root privileges."
        } else {
            ""
        }

    /** Bullet for `file_search` in Available tools. */
    fun fileSearchToolBullet(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "- file_search: Native host-side recursive file finder and text/regex search (instant, zero shell startup, skips binary and build/VCS dirs). Supports both /var/minis/ and Android host/system paths (/system, /vendor, /data, /sdcard, /host) via RootFileBridge. Prefer this over shell_execute for listing directories, finding files by glob, and searching file contents."
        } else {
            "- file_search: Native host-side recursive file finder and text/regex search under /var/minis/ (instant, zero shell startup, skips binary and build/VCS dirs). Prefer this over shell_execute for listing directories, finding files by glob, and searching file contents."
        }

    /** Optional `packet_capture` tool bullet when Root Sandbox is active for primary sessions. */
    fun packetCaptureToolBullet(snapshot: RootSandboxSnapshot, isHelper: Boolean): String {
        if (isHelper || !isRootActive(snapshot)) return ""
        return "\n- packet_capture: Real root network capture tool (does NOT occupy Android's VPN slot). For quick timed capture in ONE call, use `action='capture', mode='mitm'|'pcap'|'both', duration_sec=8` (starts, waits, stops & returns flows/packets). For continuous capture, use `start_mitm` (auto-installs System CA + QUIC UDP/443 downgrade) or `start_pcap` (built-in AF_PACKET capturer with domain/port/proto/BPF support) -> `inspect` (`flow_id` for full headers/body/cURL) -> `stop`. Artifacts live under `/var/minis/shared/captures/`."
    }

    /** Network & ICMP guideline replacing the PRoot-only `ping` hang warning when rooted. */
    fun networkAndIcmpGuideline(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "- Real Root networking is active (PRoot restrictions do NOT apply): ICMP (`ping`, `traceroute`), raw sockets (`AF_PACKET`, `tcpdump`), real netlink (`ip addr`, `ip route`, `ss`), and `iptables`/`nftables` work natively. For structured traffic inspection or HTTPS decryption, prefer the `packet_capture` tool."
        } else {
            "- ICMP is blocked by the PRoot sandbox — `ping` will hang indefinitely. Use `curl` or `wget` to test network connectivity instead."
        }

    /** File search guideline adapted for Root Sandbox host access. */
    fun fileSearchGuideline(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            "- File search & text scanning: prefer `file_search` first — it works natively on `/var/minis/` AND automatically bridges uid=0 root access on Android host/system paths (`/system`, `/vendor`, `/data`, `/sdcard`, `/host`). Inside `shell_execute`, use `rg` if installed or standard `find`/`grep` without burning a turn probing `which rg`. Always scope searches to the relevant directory (never recursively scan `/` or all of `/data` blindly)."
        } else {
            "- File search & text scanning: prefer `file_search` first for listing directories, finding files by glob, and searching text/regex under `/var/minis/` (workspace/attachments/shared/mounts) — it runs natively on host with zero shell startup. Inside `shell_execute` (e.g. scanning outside `/var/minis/` or piping command output), use `rg` if installed or standard Unix tools (`find`/`grep`) without wasting a separate turn probing `which rg`. Do NOT scan the whole filesystem: search `/var/minis/` first and widen only if clearly absent."
        }

    /** Android CLI bullet for `android-root-cli` when Root Sandbox is active. */
    fun androidRootCliBullet(snapshot: RootSandboxSnapshot): String {
        if (!isRootActive(snapshot)) return ""
        return "\n- android-root-cli — native Root Sandbox host bridge (`status`, `refresh`, `host-exec <cmd>` to execute native Android host binaries such as `am`, `pm`, `dumpsys`, `iptables`, `ip`, `getprop`, `setprop`, `logcat` directly in the Android host namespace, `remount-rw [path]` to remount read-only partitions, `mounts`). Shorthand wrappers `host-exec` and `remount-rw` are also available directly on PATH."
    }

    /** Runtime context line summarizing active sandbox mode. */
    fun runtimeSandboxLine(snapshot: RootSandboxSnapshot): String =
        if (isRootActive(snapshot)) {
            val provider = snapshot.providerName.ifBlank { "root" }
            val selinux = snapshot.selinuxContext.ifBlank { "unknown" }
            "- Sandbox runtime: Root Sandbox ACTIVE (real uid=0 Alpine chroot, provider=$provider, selinux=$selinux)"
        } else {
            "- Sandbox runtime: Standard PRoot Sandbox (unprivileged userspace, no real uid=0)"
        }

    /**
     * Detailed `<root_sandbox>` section explaining the concrete architectural
     * differences between Root Sandbox and Standard PRoot Sandbox.
     * Returns empty string when in Standard PRoot mode.
     */
    fun buildRootDifferencesSection(
        snapshot: RootSandboxSnapshot,
        isHelper: Boolean = false,
    ): String {
        if (!isRootActive(snapshot)) return ""
        val provider = snapshot.providerName.ifBlank { "root" }
        val suDetail = snapshot.suPath?.takeIf { it.isNotBlank() }?.let { ", su=$it" } ?: ""
        val selinuxDetail = snapshot.selinuxContext.takeIf { it.isNotBlank() }?.let { ", selinux=$it" } ?: ""
        return buildString {
            append("\n\n<root_sandbox>\n")
            append("Root Sandbox ACTIVE (auto-taken over, real uid=0, provider=").append(provider)
            append(suDetail).append(selinuxDetail).append(").\n")
            append("Key differences compared to Standard PRoot Sandbox:\n")
            append("1. Execution engine & privileges: `shell_execute` and Terminal run inside a real `uid=0` Alpine Linux `chroot` with per-command mount-namespace isolation (`unshare(CLONE_NEWNS)` + `MS_SLAVE`) — native execution speed with zero PRoot ptrace overhead and real Linux capabilities (`CAP_NET_RAW`, `CAP_NET_ADMIN`, `CAP_DAC_OVERRIDE`, `CAP_SYS_ADMIN`). All `/usr/local/bin/android-*` and `minis-*` offload commands continue to work transparently via the native offload client.\n")
            append("2. Full device filesystem & system directories: Unlike Standard PRoot (isolated inside app filesDir), Android's real root `/` is mounted at `/host`, and core Android trees are also directly mounted at `/system`, `/vendor`, `/product`, `/system_ext`, `/apex`, `/odm`, `/oem`, `/data`, `/sdcard`, `/storage`, `/mnt`, `/metadata`, `/linkerconfig`, `/persist`, `/efs`, `/proc`, `/sys`, and `/dev`. Both `shell_execute` and JVM file tools (`file_read`, `file_write`, `file_edit`, `file_search`) access and modify these host/system paths directly (Alpine paths like `/root`, `/etc`, `/usr`, `/tmp` remain Alpine's rootfs; Android's `/etc` is at `/host/etc`).\n")
            append("3. System partition modification & native host commands: Read-only partitions (e.g. `/system`, `/vendor`, `/product`) require `remount-rw [path]` (or `android-root-cli remount-rw [path]`) before writing — on Android 10+ dynamic EROFS partitions where physical blocks are read-only, use overlayfs/tmpfs or Magisk/KernelSU modules as indicated. Use `host-exec <cmd>` (or `android-root-cli host-exec <cmd>`) when running native Android Bionic commands (`am`, `pm`, `dumpsys`, `iptables`, `ip`, `getprop`, `setprop`, `logcat`) in the host namespace.\n")
            if (!isHelper) {
                append("4. Unrestricted networking & Real Packet Capture: ICMP (`ping`), raw sockets, `tcpdump`, `ip`, `ss`, and `iptables` all work natively. Use the `packet_capture` tool for two-layer real capture without occupying Android's VPN slot:\n")
                append("   - One-shot timed capture (fastest, 1 call): `packet_capture(action='capture', mode='mitm'|'pcap'|'both', duration_sec=8)` automatically captures, cleans up `iptables`, and returns decrypted flows / packet summaries.\n")
                append("   - Continuous background capture: `start_pcap` (L3/L4 raw PCAP -> `/var/minis/shared/captures/<session>/capture.pcap`) or `start_mitm` (L7 transparent HTTP/HTTPS decryption via loop-safe `OPENMINIS_MITM` iptables chain with auto System CA + QUIC UDP/443 fallback -> `flows.jsonl`), then `inspect` (`flow_id` for full headers/body/cURL) and `stop`.\n")
            } else {
                append("4. Unrestricted networking: ICMP (`ping`), raw sockets, `ip`, `ss`, and `iptables` work natively inside this root chroot.\n")
            }
            append("5. Root safety discipline: Operations on `/system`, `/vendor`, `/data/data/*`, `iptables`, and system properties modify the real phone immediately. Verify exact paths and flags before mutating system files, never run destructive recursive commands against `/`, `/system`, or `/data`, and stop active packet captures (`packet_capture` `stop`) when finished so NAT redirect rules are cleaned up.\n")
            append("</root_sandbox>")
        }
    }
}
