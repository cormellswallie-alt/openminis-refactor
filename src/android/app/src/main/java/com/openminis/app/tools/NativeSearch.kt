package com.openminis.app.tools

/** Optional on host JVMs. Android's default ProGuard rules preserve native names. */
internal object NativeSearch {
    val available = try {
        System.loadLibrary("minis_search")
        true
    } catch (_: UnsatisfiedLinkError) { false }

    external fun readBelow(root: ByteArray, path: ByteArray): ByteArray?
    external fun readBatchBelow(
        root: ByteArray, workspace: ByteArray, paths: Array<ByteArray>,
        interrupted: java.util.function.BooleanSupplier? = null,
    ): Array<ByteArray>?
    external fun isBusyBoxApplet(root: ByteArray, command: ByteArray): Boolean
    external fun stamp(path: ByteArray, dst: LongArray): Int
    external fun possibleMatch(data: ByteArray, terms: ByteArray, ignoreCase: Boolean): Boolean
}
