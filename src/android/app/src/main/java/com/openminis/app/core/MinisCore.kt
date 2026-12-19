package com.openminis.app.core

import androidx.annotation.Keep

/** ABI 10. Nullable results mean the input is outside the native operation's domain. */
@Keep
internal object MinisCore {
    val available: Boolean = try {
        System.loadLibrary("minis_core")
        abi() == 10
    } catch (_: UnsatisfiedLinkError) { false }

    external fun outline(input: ByteArray): ByteArray?
    external fun rank(offsets: IntArray, edges: IntArray): DoubleArray?
    private external fun abi(): Int
    external fun find(input: ByteArray, terms: ByteArray, fold: Boolean, limit: Int): IntArray?
    external fun facts(input: ByteArray, extension: ByteArray): ByteArray?
    external fun patch(old: ByteArray, new: ByteArray, budget: Int): ByteArray?
    external fun sanitize(text: CharArray): CharArray?
    external fun count(utf8: ByteArray, encoding: Int): Int
    external fun read(
        root: ByteArray, workspace: ByteArray?, paths: Array<ByteArray>, op: Int, lines: Int,
        interrupted: java.util.function.BooleanSupplier?,
    ): Array<ByteArray>?
}
