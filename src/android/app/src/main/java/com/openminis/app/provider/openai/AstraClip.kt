package com.openminis.app.provider.openai

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/** Only for relays that accept audio_url and image_url but reject video_read. */
internal data class AstraClip(val durationMs: Long, val sound: Sound?, val frames: List<Pair<Long, File>>) {
    data class Sound(val file: File, val format: GptInputs.Format)

    companion object {
        // Sample interval midpoints to avoid end-of-stream seeks and duplicate boundary frames.
        fun timestamps(duration: Long): List<Long> {
            if (duration <= 0) throw LLMError.ProviderError("Cannot read MP4 duration")
            val count = ((duration - 1) / 500 + 1).coerceIn(1, 24).toInt()
            return List(count) { i -> (2L * i + 1) * duration / (2 * count) }
        }

        fun readAndroidClip(source: File, dir: File, scope: CoroutineScope): AstraClip {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(source.absolutePath)
                fun number(key: Int) = reader.extractMetadata(key)?.toLongOrNull() ?: 0L
                val ms = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val scale = (768.0 / max(width, height).coerceAtLeast(1)).coerceAtMost(1.0)
                val times = timestamps(ms)
                val audio = extractAudio(source, dir, ms, scope)
                if (audio == null && reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") {
                    throw LLMError.ProviderError("Cannot read the soundtrack. Use MP4 with AAC audio.")
                }
                val w = (width * scale).roundToInt().coerceAtLeast(1)
                val h = (height * scale).roundToInt().coerceAtLeast(1)
                val frames = times.mapNotNull { time ->
                    scope.ensureActive()
                    val option = MediaMetadataRetriever.OPTION_CLOSEST
                    val frame = if (Build.VERSION.SDK_INT >= 27 && width > 0 && height > 0) {
                        reader.getScaledFrameAtTime(time * 1000, option, w, h)
                    } else {
                        val raw = reader.getFrameAtTime(time * 1000, option) ?: return@mapNotNull null
                        if (scale == 1.0) raw else try {
                            Bitmap.createScaledBitmap(raw, w, h, true)
                        } finally { raw.recycle() }
                    } ?: return@mapNotNull null
                    try {
                        val jpg = File.createTempFile("frame-", ".jpg", dir)
                        if (jpg.outputStream().buffered().use { frame.compress(Bitmap.CompressFormat.JPEG, 83, it) }) time to jpg else null
                    } finally { frame.recycle() }
                }
                if (frames.isEmpty()) throw LLMError.ProviderError("Cannot decode MP4 frames")
                return AstraClip(ms, audio, frames)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LLMError) {
                throw e
            } catch (e: Exception) {
                throw LLMError.ProviderError("Cannot read video. Use an MP4 file with H.264 video and AAC audio.")
            } finally { runCatching { reader.release() } }
        }

        /** Copy compressed packets, preserving the original speech, background sounds and music. */
        private fun extractAudio(source: File, dir: File, ms: Long, scope: CoroutineScope): Sound? {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.absolutePath)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
                if (ms > 1_200_000L) throw LLMError.ProviderError("Video soundtrack exceeds 20 minutes")
                val format = extractor.getTrackFormat(track)
                val type = when (format.getString(MediaFormat.KEY_MIME)) {
                    MediaFormat.MIMETYPE_AUDIO_AAC -> GptInputs.Format.M4A
                    MediaFormat.MIMETYPE_AUDIO_MPEG -> GptInputs.Format.MP3
                    else -> throw LLMError.ProviderError("Unsupported MP4 soundtrack. Use AAC or MP3 audio.")
                }
                val target = File(dir, "${UUID.randomUUID()}.${type.ext}")
                extractor.selectTrack(track)
                val buffer = ByteBuffer.allocateDirect(256 * 1024)
                val info = MediaCodec.BufferInfo()
                val mux = if (type == GptInputs.Format.M4A) MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) else null
                val raw = if (mux == null) target.outputStream().channel else null
                var total = 0L
                try {
                    val index = mux?.addTrack(format) ?: 0
                    mux?.start()
                    while (true) {
                        scope.ensureActive()
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        total += size
                        if (total > 37_500_000L) throw LLMError.ProviderError("Soundtrack too large for inline audio")
                        buffer.position(0)
                        buffer.limit(size)
                        if (mux != null) {
                            info.set(0, size, extractor.sampleTime.coerceAtLeast(0), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            mux.writeSampleData(index, buffer, info)
                        } else while (buffer.hasRemaining()) requireNotNull(raw).write(buffer)
                        if (!extractor.advance()) break
                    }
                    mux?.stop()
                } finally {
                    raw?.close()
                    runCatching { mux?.release() }
                }
                if (total == 0L) throw LLMError.ProviderError("Empty MP4 soundtrack")
                return Sound(target, type)
            } finally { extractor.release() }
        }
    }
}
