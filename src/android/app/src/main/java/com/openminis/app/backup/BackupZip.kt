package com.openminis.app.backup

import com.openminis.app.logging.AppLogger
import com.openminis.app.backup.BackupBlobStore.Companion.toHex
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP packaging for `.minisbak`, on both sides of the wire.
 *
 * Both current readers support ZIP64. Large entries stay STORED so that
 * extraction remains streaming even for a single multi-gigabyte file.
 */
object BackupZip {
    private const val TAG = "Backup"

    /**
     * [T-android-restore-gc-storm] Shared copy-buffer size. 256KB stays under
     * ART's Large Object Space threshold's practical impact zone while still
     * amortising syscalls; the buffer is allocated ONCE per archive/extract
     * call and reused across members, so the size no longer multiplies by the
     * package's file count.
     */
    private const val COPY_BUFFER_BYTES = 256 * 1024

    /**
     * [T-android-zip-store-by-content] How much of a member to sniff.
     *
     * Bounded on purpose: the probe exists to avoid a full deflate pass, so it
     * must not scale with the member. 64 KB is enough for both the magic check
     * and a representative entropy sample.
     */
    private const val PROBE_BYTES = 64 * 1024

    /**
     * Largest member that may be DEFLATED.
     *
     * Not a compression judgement — a memory one. iOS's reader inflates a
     * DEFLATE member as a single in-memory unit, so the cap is what keeps a
     * huge member from becoming one huge allocation on the restoring device.
     * 32 MB comfortably covers the jsonl families this change exists for while
     * leaving every large blob on the STORED path it was already using.
     */
    private const val MAX_DEFLATE_BYTES = 32L * 1024 * 1024

    /**
     * Leading bytes of formats that already carry their own compression.
     * Checked before the entropy probe because they are exact.
     */
    private val INCOMPRESSIBLE_MAGIC: List<ByteArray> = listOf(
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),                 // JPEG
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),                             // PNG
        byteArrayOf(0x47, 0x49, 0x46, 0x38),                                      // GIF8
        byteArrayOf(0x52, 0x49, 0x46, 0x46),                                      // RIFF (WebP/WAV/AVI)
        byteArrayOf(0x50, 0x4B, 0x03, 0x04),                                      // ZIP
        byteArrayOf(0x25, 0x50, 0x44, 0x46),                                      // %PDF
        byteArrayOf(0x49, 0x44, 0x33),                                            // MP3 w/ ID3
        byteArrayOf(0xFF.toByte(), 0xFB.toByte()),                                // MP3 frame
        byteArrayOf(0x4F, 0x67, 0x67, 0x53),                                      // OggS
        byteArrayOf(0x66, 0x4C, 0x61, 0x43),                                      // FLAC
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()),                    // Matroska/WebM
        byteArrayOf(0x42, 0x5A, 0x68),                                            // BZh
        byteArrayOf(0x1F, 0x8B.toByte()),                                         // gzip
        byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A),                       // xz
        byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C),        // 7z
        byteArrayOf(0x52, 0x61, 0x72, 0x21),                                      // Rar!
    )

    class ZipException(message: String) : Exception(message)

    // MARK: - Writing

    fun archive(staging: File, destination: File) = archive(staging, destination, emptyMap())

    /** Sources are immutable descriptors, never paths from the package index. */
    internal fun archive(
        staging: File,
        destination: File,
        sources: Map<String, BackupBlobStore.Source>,
        checkActive: () -> Unit = {},
        consumeStaging: Boolean = false,
    ) {
        destination.outputStream().use { archiveTo(staging, it, sources, checkActive, consumeStaging) }
    }

    internal fun archiveTo(
        staging: File,
        output: java.io.OutputStream,
        sources: Map<String, BackupBlobStore.Source>,
        checkActive: () -> Unit,
        consumeStaging: Boolean,
        onPercent: ((Int) -> Unit)? = null,
    ) {
        val base = staging.canonicalFile
        val buf = ByteArray(COPY_BUFFER_BYTES)
        val total = sources.values.sumOf { it.size }
        var sent = 0L
        var previous = -1
        val tick: (Int) -> Unit = { n ->
            sent += n
            val percent = if (total == 0L) 100 else (sent * 100 / total).toInt()
            if (percent != previous) { previous = percent; onPercent?.invoke(percent) }
        }
        ZipOutputStream(output.buffered(COPY_BUFFER_BYTES)).use { zos ->
            zos.setLevel(java.util.zip.Deflater.BEST_SPEED)
            for (file in base.walkTopDown().onFail { _, error -> throw error }) {
                if (!file.isFile) continue
                checkActive()
                val name = file.relativeTo(base).invariantPath()
                writeEntry(zos, name, file, buf, null, checkActive)
                if (consumeStaging) file.delete()
            }
            for ((name, source) in sources) {
                checkActive()
                writeEntry(zos, name, source.file, buf, source, checkActive, tick)
            }
        }
    }

    /**
     * [T-android-zip-store-by-content] Write one member, choosing STORED or
     * DEFLATED from what the member actually contains.
     *
     * Every entry used to be STORED unconditionally. That is right for the
     * media blobs — they carry their own compression, and deflating them costs
     * CPU on the way in and again on every restore — but it was also being
     * applied to the `data/` jsonl members, which are the bulk of a text-heavy
     * package and compress to roughly a sixth of their size. On a measured
     * Android package `data/messages.jsonl` alone was 7.11 MB of 10.4 MB,
     * stored raw, and every byte is re-uploaded on every backup.
     *
     * The mirror of iOS `BackupZipWriter.shouldStore` (1fbcf5886), which had
     * the opposite half of the same bug: it decided from the filename
     * extension, and blobs are content-addressed with no extension, so it
     * deflated 22,845 of 23,206 entries including all the photos and video.
     * One writer stored everything, the other deflated everything; both now
     * decide from content.
     */
    private fun writeEntry(
        zos: ZipOutputStream, name: String, file: File, buf: ByteArray,
        source: BackupBlobStore.Source?, checkActive: () -> Unit, tick: ((Int) -> Unit)? = null,
    ) {
        val size = source?.size ?: file.length()
        // A DEFLATE entry forces the iOS reader to inflate the WHOLE member
        // into one allocation (`compression_decode_buffer`,
        // BackupZipExtractor.swift:364) — an app with a jetsam history cannot
        // hand it a multi-hundred-MB member. So size gates the decision before
        // content does: anything large is stored no matter how well it would
        // compress. The members that motivated this change are the jsonl
        // families, which are megabytes, not hundreds of them.
        val deflatable = size <= MAX_DEFLATE_BYTES && !name.endsWith(".enc") && !shouldStore(file, buf)
        val entry = ZipEntry(name).apply { time = file.lastModified() }
        if (deflatable) {
            entry.method = ZipEntry.DEFLATED
        } else {
            entry.method = ZipEntry.STORED
            entry.size = size
            entry.compressedSize = size
            entry.crc = source?.crc ?: checksum(file, buf, checkActive)
        }
        zos.putNextEntry(entry)
        val hash = source?.let { java.security.MessageDigest.getInstance("SHA-256") }
        file.inputStream().use { input ->
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n < 0) break
                hash?.update(buf, 0, n)
                zos.write(buf, 0, n)
                tick?.invoke(n)
            }
        }
        if (hash != null && hash.digest().toHex() != name.substringAfterLast('/')) {
            throw ZipException("File changed during backup: ${file.name}")
        }
        zos.closeEntry()
    }

    /**
     * True when the member will not meaningfully shrink, so deflating it would
     * only burn CPU here and again on every restore.
     *
     * Magic first — exact, and it covers the blobs that matter. The entropy
     * probe runs only when the magic says nothing, and reads a bounded sample
     * rather than the whole file, so the check cannot itself become the cost
     * it exists to avoid.
     */
    internal fun shouldStore(file: File, buf: ByteArray): Boolean {
        val head = ByteArray(minOf(PROBE_BYTES.toLong(), file.length()).toInt())
        if (head.isEmpty()) return true // Nothing to compress.
        file.inputStream().use { input ->
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
            if (read < head.size) return shouldStoreBytes(head.copyOf(read))
        }
        return shouldStoreBytes(head)
    }

    /** Split out so a test can drive the decision without touching disk. */
    internal fun shouldStoreBytes(head: ByteArray): Boolean {
        if (head.isEmpty()) return true
        for (magic in INCOMPRESSIBLE_MAGIC) {
            if (head.size >= magic.size && magic.indices.all { head[it] == magic[it] }) return true
        }
        // ISO base media (MP4 / MOV / M4A / HEIC / AVIF): "ftyp" at byte 4,
        // not 0, so it cannot be expressed as a leading-bytes match.
        if (head.size >= 8 && head[4] == 0x66.toByte() && head[5] == 0x74.toByte() &&
            head[6] == 0x79.toByte() && head[7] == 0x70.toByte()
        ) {
            return true
        }
        // Deflate the sample and see whether it was worth it. Under a 5% gain
        // the pass does not pay for itself — here, or on the restore that has
        // to undo it.
        val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED, true)
        try {
            deflater.setInput(head)
            deflater.finish()
            val out = ByteArray(head.size + 64)
            var total = 0
            while (!deflater.finished() && total < out.size) {
                val n = deflater.deflate(out, total, out.size - total)
                if (n == 0) break
                total += n
            }
            // Did not finish inside the bound → it is not shrinking. Store it.
            if (!deflater.finished()) return true
            return total > (head.size * 95) / 100
        } finally {
            deflater.end()
        }
    }

    private fun checksum(file: File, buf: ByteArray, checkActive: () -> Unit): Long {
        val crc = CRC32()
        file.inputStream().use { input ->
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    // MARK: - Reading

    /**
     * Extract every entry of [zipFile] under [destination].
     *
     * Uses a forward [ZipInputStream] scan rather than random access, so a
     * package whose central directory is damaged still yields whatever
     * precedes the damage — the same tolerance iOS's forward-scan rescue path
     * provides.
     */
    fun extract(zipFile: File, destination: File, onProgress: ((String) -> Unit)? = null) {
        destination.mkdirs()
        val root = destination.canonicalFile
        // [T-android-restore-gc-storm] One buffer for the whole archive, not
        // one per entry — see `archive` for the GC storm the per-entry
        // allocation caused during a large restore.
        val buf = ByteArray(COPY_BUFFER_BYTES)
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val out = safeResolve(root, entry.name)
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().buffered().use { sink ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            sink.write(buf, 0, n)
                        }
                    }
                    onProgress?.invoke(entry.name)
                }
                zis.closeEntry()
            }
        }
    }

    /**
     * Read one small entry by name, without extracting the archive.
     *
     * Names are matched on suffix as well as equality: iOS packages the
     * staging tree through `NSFileCoordinator(.forUploading)`, which wraps
     * everything in an outer folder, so entries arrive as
     * `minisbak-<uuid>/manifest.json` rather than bare `manifest.json`.
     */
    fun readEntry(zipFile: File, name: String, maxBytes: Int = 32 * 1024 * 1024): ByteArray? {
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == name || entry.name.endsWith("/$name")) {
                    return zis.readAtMost(maxBytes)
                }
                zis.closeEntry()
            }
        }
        return null
    }

    /** Entry names in the archive, in stream order. */
    fun listEntries(zipFile: File): List<String> {
        val out = mutableListOf<String>()
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out.add(entry.name)
                zis.closeEntry()
            }
        }
        return out
    }

    /**
     * Strip the outer wrapper directory iOS's zipper adds, if there is one.
     *
     * After extraction the real package root may be `<dest>/minisbak-<uuid>/`
     * rather than `<dest>/`. Detected by looking for `manifest.json`, which
     * every package has at its root by definition.
     */
    fun packageRoot(extracted: File): File {
        if (File(extracted, "manifest.json").exists()) return extracted
        val dirs = extracted.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val wrapped = dirs.firstOrNull { File(it, "manifest.json").exists() }
        if (wrapped != null) {
            AppLogger.info(TAG, "[Backup] package root is wrapped in '${wrapped.name}'")
            return wrapped
        }
        return extracted
    }

    /**
     * §5.5's path-traversal rule: a malicious package must not write outside
     * the destination. Absolute paths and any `..` component are refused
     * rather than normalised away.
     */
    private fun safeResolve(root: File, entryName: String): File {
        if (entryName.startsWith("/") || entryName.startsWith("\\")) {
            throw ZipException("Refusing unsafe entry path: $entryName")
        }
        val parts = entryName.split('/', '\\').filter { it.isNotEmpty() }
        if (parts.any { it == ".." }) {
            throw ZipException("Refusing unsafe entry path: $entryName")
        }
        val resolved = parts.fold(root) { acc, part -> File(acc, part) }
        // Belt and braces: a symlink or exotic name must not escape either.
        if (!resolved.canonicalPath.startsWith(root.canonicalPath + File.separator) &&
            resolved.canonicalPath != root.canonicalPath
        ) {
            throw ZipException("Refusing unsafe entry path: $entryName")
        }
        return resolved
    }

    private fun File.invariantPath(): String = path.replace(File.separatorChar, '/')

    private fun InputStream.readAtMost(max: Int): ByteArray {
        val buf = ByteArray(minOf(max, 64 * 1024))
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < max) {
            val n = read(buf, 0, minOf(buf.size, max - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}

// The `copyTo(out, bufferSize)` helper that used to live here is deliberately
// gone: it allocated its buffer per call, which is exactly the per-member
// allocation storm [T-android-restore-gc-storm] removed. Callers now thread
// one reusable buffer through the whole archive/extract operation.
