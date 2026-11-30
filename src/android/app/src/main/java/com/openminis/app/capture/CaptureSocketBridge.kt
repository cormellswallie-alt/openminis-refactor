package com.openminis.app.capture

import android.content.Context
import com.openminis.app.sandbox.root.RootSandboxManager
import java.io.File
import java.io.FileDescriptor
import java.lang.reflect.Field
import java.net.Socket
import java.net.SocketImpl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge for Linux `SO_ORIGINAL_DST` / `IP6T_SO_ORIGINAL_DST` lookups on
 * sockets transparently redirected by `iptables -t nat ... -j REDIRECT`.
 */
object CaptureSocketBridge {

    private val jniLoaded: Boolean = try {
        System.loadLibrary("minis_capture_jni")
        true
    } catch (_: Throwable) {
        false
    }

    external fun nativeGetOriginalDst(fd: Int): String?

    fun isNativeAvailable(): Boolean = jniLoaded

    fun getOriginalDestination(socket: Socket): Pair<String, Int>? {
        if (!jniLoaded) return null
        val fdInt = extractSocketFd(socket) ?: return null
        if (fdInt < 0) return null
        val raw = runCatching { nativeGetOriginalDst(fdInt) }.getOrNull()
        return parseHostPort(raw)
    }

    internal fun parseHostPort(raw: String?): Pair<String, Int>? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val host: String
        val portStr: String
        if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket <= 1) return null
            if (closeBracket + 2 > trimmed.length || trimmed[closeBracket + 1] != ':') return null
            host = trimmed.substring(1, closeBracket).trim()
            portStr = trimmed.substring(closeBracket + 2).trim()
        } else {
            val lastColon = trimmed.lastIndexOf(':')
            if (lastColon <= 0 || lastColon == trimmed.length - 1) return null
            // Unbracketed IPv6 without explicit brackets is ambiguous; reject multiple colons.
            if (trimmed.indexOf(':') != lastColon) return null
            host = trimmed.substring(0, lastColon).trim()
            portStr = trimmed.substring(lastColon + 1).trim()
        }

        if (host.isEmpty()) return null
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return host to port
    }

    private fun extractSocketFd(socket: Socket): Int? {
        val fdObj = extractFileDescriptor(socket) ?: return null
        return extractIntFromFileDescriptor(fdObj)
    }

    private fun extractFileDescriptor(socket: Socket): FileDescriptor? {
        // 1. Android Socket#getFileDescriptor$()
        runCatching {
            val method = Socket::class.java.getDeclaredMethod("getFileDescriptor$")
            method.isAccessible = true
            val result = method.invoke(socket) as? FileDescriptor
            if (result != null) return result
        }

        // 2. Reflection into Socket.impl -> SocketImpl.fd
        val impl: Any? = runCatching {
            val implField = findField(socket.javaClass, "impl")
            implField?.isAccessible = true
            implField?.get(socket)
        }.getOrNull() ?: runCatching {
            val getImpl = Socket::class.java.getDeclaredMethod("getImpl")
            getImpl.isAccessible = true
            getImpl.invoke(socket)
        }.getOrNull()

        if (impl != null) {
            runCatching {
                val fdField = findField(impl.javaClass, "fd")
                fdField?.isAccessible = true
                val fd = fdField?.get(impl) as? FileDescriptor
                if (fd != null) return fd
            }
            if (impl is SocketImpl) {
                runCatching {
                    val getFd = SocketImpl::class.java.getDeclaredMethod("getFileDescriptor")
                    getFd.isAccessible = true
                    val fd = getFd.invoke(impl) as? FileDescriptor
                    if (fd != null) return fd
                }
            }
        }
        return null
    }

    private fun extractIntFromFileDescriptor(fd: FileDescriptor): Int? {
        // 1. Android FileDescriptor#getInt$()
        runCatching {
            val method = FileDescriptor::class.java.getDeclaredMethod("getInt$")
            method.isAccessible = true
            val v = method.invoke(fd) as? Int
            if (v != null && v >= 0) return v
        }
        // 2. Android `descriptor` field or OpenJDK `fd` field
        for (name in arrayOf("descriptor", "fd")) {
            runCatching {
                val f = findField(fd.javaClass, name)
                if (f != null) {
                    f.isAccessible = true
                    val v = f.getInt(fd)
                    if (v >= 0) return v
                }
            }
        }
        return null
    }

    private fun findField(startClass: Class<*>, fieldName: String): Field? {
        var cls: Class<*>? = startClass
        while (cls != null && cls != Any::class.java) {
            try {
                return cls.getDeclaredField(fieldName)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        return null
    }
}

/**
 * Resolves local ephemeral ports to Android UIDs via `/proc/net/{tcp,tcp6,udp,udp6}`
 * and caches UID -> package name lookups through [android.content.pm.PackageManager].
 */
object SocketUidResolver {

    private const val TABLE_CACHE_TTL_MS = 300L
    private const val ROOT_REFRESH_MIN_INTERVAL_MS = 1000L
    private val procNetPaths = listOf(
        "/proc/net/tcp",
        "/proc/net/tcp6",
        "/proc/net/udp",
        "/proc/net/udp6",
    )

    private val tableLock = Any()
    private val lastRefreshMs = AtomicLong(0L)
    private val lastRootRefreshMs = AtomicLong(0L)
    @Volatile
    private var tcpPortToUid: Map<Int, Int> = emptyMap()
    @Volatile
    private var udpPortToUid: Map<Int, Int> = emptyMap()

    private val uidToPackageCache = ConcurrentHashMap<Int, String>()

    /**
     * Parses a single line from `/proc/net/tcp`, `/proc/net/tcp6`, `/proc/net/udp`,
     * or `/proc/net/udp6` into `localPort to uid`.
     *
     * Example line:
     * `   0: 0100007F:C350 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10234 0 12345 ...`
     */
    internal fun parseProcNetLine(line: String): Pair<Int, Int>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("sl")) return null
        val tokens = trimmed.split(Regex("\\s+"))
        if (tokens.size < 8) return null
        if (!tokens[0].endsWith(":")) return null

        val localAddr = tokens[1]
        val colonIdx = localAddr.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx == localAddr.length - 1) return null

        val localPort = localAddr.substring(colonIdx + 1).toIntOrNull(16) ?: return null
        if (localPort !in 1..65535) return null

        val uid = tokens[7].toIntOrNull() ?: return null
        if (uid < 0) return null

        return localPort to uid
    }

    fun resolveUidForLocalPort(localPort: Int, protocol: String? = null): Int {
        if (localPort !in 1..65535) return -1
        val isUdp = protocol?.equals("UDP", ignoreCase = true) == true
        val isTcp = protocol?.equals("TCP", ignoreCase = true) == true

        fun lookupCurrent(): Int {
            return when {
                isTcp -> tcpPortToUid[localPort] ?: -1
                isUdp -> udpPortToUid[localPort] ?: -1
                else -> tcpPortToUid[localPort] ?: udpPortToUid[localPort] ?: -1
            }
        }

        val cached = lookupCurrent()
        val now = System.currentTimeMillis()
        if (cached >= 0 && (now - lastRefreshMs.get()) < TABLE_CACHE_TTL_MS) {
            return cached
        }

        refreshTables(force = cached < 0)
        return lookupCurrent()
    }

    fun resolvePackageName(context: Context?, uid: Int): String {
        if (uid < 0) return ""
        uidToPackageCache[uid]?.let { return it }

        val resolved = when (uid) {
            0 -> "root"
            1000 -> "android.uid.system"
            1001 -> "android.uid.phone"
            2000 -> "com.android.shell"
            else -> {
                val pkgs = runCatching {
                    context?.packageManager?.getPackagesForUid(uid)
                }.getOrNull()
                when {
                    pkgs == null || pkgs.isEmpty() -> "uid:$uid"
                    pkgs.size == 1 -> pkgs[0]
                    else -> pkgs.sorted().first()
                }
            }
        }

        if (uidToPackageCache.size > 512) {
            uidToPackageCache.clear()
        }
        uidToPackageCache[uid] = resolved
        return resolved
    }

    fun resolveUidAndPackage(
        context: Context?,
        localPort: Int,
        protocol: String? = null,
    ): Pair<Int, String> {
        val uid = resolveUidForLocalPort(localPort, protocol)
        if (uid < 0) return -1 to ""
        return uid to resolvePackageName(context, uid)
    }

    fun clearCaches() {
        uidToPackageCache.clear()
        tcpPortToUid = emptyMap()
        udpPortToUid = emptyMap()
        lastRefreshMs.set(0L)
        lastRootRefreshMs.set(0L)
    }

    private fun refreshTables(force: Boolean) {
        synchronized(tableLock) {
            val now = System.currentTimeMillis()
            if (!force && (now - lastRefreshMs.get()) < TABLE_CACHE_TTL_MS) return

            val tcpMap = HashMap<Int, Int>(128)
            val udpMap = HashMap<Int, Int>(64)

            val directSucceeded = readProcNetDirectly(tcpMap, udpMap)
            if (directSucceeded) {
                tcpPortToUid = tcpMap
                udpPortToUid = udpMap
                lastRefreshMs.set(System.currentTimeMillis())
                return
            }

            // Never spawn `su` on every packet cache miss; enforce a strict cooldown
            // so the PCAP reader thread stays responsive and never drops packets.
            if (RootSandboxManager.isRootActive && (now - lastRootRefreshMs.get()) >= ROOT_REFRESH_MIN_INTERVAL_MS) {
                lastRootRefreshMs.set(now)
                readProcNetViaRoot(tcpMap, udpMap)
                if (tcpMap.isNotEmpty() || udpMap.isNotEmpty()) {
                    tcpPortToUid = tcpMap
                    udpPortToUid = udpMap
                }
                lastRefreshMs.set(System.currentTimeMillis())
            }
        }
    }

    private fun readProcNetDirectly(
        tcpMap: MutableMap<Int, Int>,
        udpMap: MutableMap<Int, Int>,
    ): Boolean {
        var parsedAny = false
        for (path in procNetPaths) {
            val file = File(path)
            if (!file.canRead()) continue
            val target = if (path.contains("udp")) udpMap else tcpMap
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            for (line in lines) {
                val pair = parseProcNetLine(line) ?: continue
                target[pair.first] = pair.second
                parsedAny = true
            }
        }
        return parsedAny
    }

    private fun readProcNetViaRoot(
        tcpMap: MutableMap<Int, Int>,
        udpMap: MutableMap<Int, Int>,
    ) {
        val script = """
            echo "===TCP==="
            cat /proc/net/tcp /proc/net/tcp6 2>/dev/null
            echo "===UDP==="
            cat /proc/net/udp /proc/net/udp6 2>/dev/null
        """.trimIndent()
        val res = runCatching {
            RootSandboxManager.execRoot(
                shellScript = script,
                timeoutMs = 3_000L,
                globalMountNamespace = false,
            )
        }.getOrNull() ?: return

        var currentMap: MutableMap<Int, Int> = tcpMap
        res.stdout.lineSequence().forEach { line ->
            when (line.trim()) {
                "===TCP===" -> currentMap = tcpMap
                "===UDP===" -> currentMap = udpMap
                else -> {
                    val pair = parseProcNetLine(line)
                    if (pair != null) {
                        currentMap[pair.first] = pair.second
                    }
                }
            }
        }
    }
}
