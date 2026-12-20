package com.openminis.app.core

import androidx.annotation.Keep

/** ABI 12. Nullable results mean the input is outside the native operation's domain. */
@Keep
internal object MinisCore {
    val available: Boolean = try {
        System.loadLibrary("minis_core")
        abi() == 12
    } catch (_: UnsatisfiedLinkError) { false }

    external fun deltas(bytes: ByteArray, mode: Int): ByteArray?
    external fun grams(bytes: ByteArray, query: Boolean): ByteArray?
    external fun entries(dir: ByteArray, names: ByteArray): LongArray?
    external fun forget(path: ByteArray)
    external fun slice(path: ByteArray, offset: Int, limit: Int, capacity: Int, tail: Boolean,
        cache: Boolean, info: IntArray, interrupted: java.util.function.BooleanSupplier): ByteArray?
    external fun replaceFile(base: ByteArray, path: ByteArray, old: ByteArray, replacement: ByteArray,
        all: Boolean, interrupted: java.util.function.BooleanSupplier): ByteArray?
    external fun outline(input: ByteArray): ByteArray?
    external fun rank(offsets: IntArray, edges: IntArray): DoubleArray?
    private external fun abi(): Int
    external fun find(input: ByteArray, terms: ByteArray, fold: Boolean, limit: Int): IntArray?
    external fun facts(input: ByteArray, extension: ByteArray): ByteArray?
    external fun patch(old: ByteArray, new: ByteArray, budget: Int): ByteArray?
    external fun sanitize(text: CharArray): CharArray?
    external fun count(utf8: ByteArray, encoding: Int): Int
    external fun concatenate(root: ByteArray, workspace: ByteArray, paths: Array<ByteArray>,
        interrupted: java.util.function.BooleanSupplier?): String?
    external fun read(
        root: ByteArray, workspace: ByteArray?, paths: Array<ByteArray>, op: Int, lines: Int,
        interrupted: java.util.function.BooleanSupplier?,
    ): Array<ByteArray>?
    external fun scores(terms: Array<ByteArray>, docs: Array<ByteArray>): DoubleArray?
    external fun sealedEnd(text: CharArray, from: Int): Int
    external fun colors(text: CharArray, language: ByteArray): IntArray?
    external fun treeBytes(paths: Array<ByteArray>, shared: Boolean, check: Runnable): LongArray?
    external fun checksums(path: ByteArray, size: Long, check: java.util.function.LongConsumer?): ByteArray?
}
