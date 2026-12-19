package com.openminis.app.sandbox

import com.openminis.app.tools.NativeSearch
import java.io.File

/** Additional checks for committed batches. Never execute or follow a guest applet on the host. */
internal object HostReadPolicy {
    const val DEFAULT_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/bin"
    private val overrides = setOf("PATH", "ENV", "LD_PRELOAD", "LD_LIBRARY_PATH")

    fun allowsEnvironment(defaults: Map<String, String>, extra: Map<String, String>): Boolean =
        defaults["PATH"] == DEFAULT_PATH && (defaults["ENV"] ?: "/etc/profile") == "/etc/profile" &&
            "LD_PRELOAD" !in defaults && "LD_LIBRARY_PATH" !in defaults && extra.keys.none { it in overrides }

    fun busyBox(root: File, op: String): Boolean =
        NativeSearch.available && NativeSearch.isBusyBoxApplet(root.absolutePath.toByteArray(), op.toByteArray())
}
