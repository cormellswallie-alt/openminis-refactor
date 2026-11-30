package com.openminis.app.sandbox.root

import java.io.File

/**
 * Pure JVM-testable path resolver mapping Linux paths inside the Root Sandbox
 * to either the real Android host filesystem or the Alpine rootfs.
 *
 * When Root Sandbox is active:
 *   - `/host` and `/host/...` map directly to the real Android root `/` (e.g.
 *     `/host/etc/hosts` -> `/etc/hosts`).
 *   - [DIRECT_HOST_PREFIXES] (`/system`, `/vendor`, `/data`, `/sdcard`, etc.)
 *     map 1:1 to their real Android host paths because [RootChrootEngine]
 *     bind-mounts them at the same paths inside the chroot.
 *   - Everything else (`/var/minis/...`, `/root/...`, `/etc/...`, `/tmp/...`)
 *     resolves inside the Alpine rootfs (or session bind mounts handled upstream).
 */
object RootPathResolver {
    const val HOST_PREFIX = "/host"

    val DIRECT_HOST_PREFIXES: List<String> = listOf(
        "/system",
        "/vendor",
        "/product",
        "/system_ext",
        "/apex",
        "/odm",
        "/oem",
        "/data",
        "/sdcard",
        "/storage",
        "/mnt",
        "/metadata",
        "/linkerconfig",
        "/persist",
        "/efs",
        "/proc",
        "/sys",
        "/dev",
    )

    data class ResolvedPath(
        val hostFile: File,
        val isAndroidHostPath: Boolean,
        val normalizedLinuxPath: String,
    )

    /** Returns `true` when [linuxPath] targets the real Android host filesystem. */
    fun isAndroidHostPath(linuxPath: String): Boolean =
        resolveHostTargetPath(linuxPath) != null

    /**
     * Resolve [linuxPath] to a real Android host path string if it targets the
     * host filesystem, or `null` if it belongs to the Alpine rootfs / `/var/minis/...`.
     */
    fun resolveHostTargetPath(linuxPath: String): String? {
        val normalized = normalizeLinuxPath(linuxPath)
        if (normalized == HOST_PREFIX) return "/"
        if (normalized.startsWith("$HOST_PREFIX/")) {
            val stripped = normalized.removePrefix(HOST_PREFIX)
            return if (stripped.isEmpty()) "/" else stripped
        }
        for (prefix in DIRECT_HOST_PREFIXES) {
            if (normalized == prefix || normalized.startsWith("$prefix/")) {
                return normalized
            }
        }
        return null
    }

    /**
     * Resolve [linuxPath] in Root Sandbox mode to either a real Android host
     * [File] or a file inside [rootfsDir].
     */
    fun resolveForRootMode(linuxPath: String, rootfsDir: File): ResolvedPath {
        val normalized = normalizeLinuxPath(linuxPath)
        val hostTarget = resolveHostTargetPath(normalized)
        if (hostTarget != null) {
            return ResolvedPath(
                hostFile = File(hostTarget),
                isAndroidHostPath = true,
                normalizedLinuxPath = normalized,
            )
        }
        val rel = normalized.removePrefix("/")
        val rootfsFile = if (rel.isEmpty()) rootfsDir else File(rootfsDir, rel)
        return ResolvedPath(
            hostFile = rootfsFile,
            isAndroidHostPath = false,
            normalizedLinuxPath = normalized,
        )
    }

    /**
     * Lexically normalize a POSIX path (collapse `//`, resolve `.` and `..`,
     * strip trailing slash except for `/`).
     */
    internal fun normalizeLinuxPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"

        val segments = ArrayDeque<String>()
        for (part in trimmed.split('/')) {
            when (part) {
                "", "." -> continue
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(part)
            }
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }
}
