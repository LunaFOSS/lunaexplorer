package com.lunaexplorer.app.ui

import android.net.Uri
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import com.lunaexplorer.app.playback.MAX_SUBTITLE_BYTES
import com.lunaexplorer.app.playback.PlaybackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal data class AssSubtitleData(
    val codecPrivate: ByteArray? = null,
    val script: ByteArray? = null,
    val events: List<AssSubtitleEvent> = emptyList(),
    val fonts: List<AssSubtitleFont> = emptyList(),
)

internal data class AssSubtitleEvent(val bytes: ByteArray, val startMs: Long, val durationMs: Long)
internal data class AssSubtitleFont(val name: String, val bytes: ByteArray)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun isAssTrack(format: Format): Boolean = format.drmInitData == null &&
    (format.sampleMimeType == MimeTypes.TEXT_SSA ||
        format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES && format.codecs == MimeTypes.TEXT_SSA)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal suspend fun readAssSubtitles(
    source: PlaybackSource,
    identity: MediaTrackIdentity,
    endTimeUs: Long? = null,
    onProgress: (Float?) -> Unit = {},
): AssSubtitleData {
    val context = currentCoroutineContext()
    return runInterruptible(Dispatchers.IO) {
        val ass = MatroskaAssTrack(identity, endTimeUs, onProgress)
        val output = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        }
        // Most A/V packets are skipped; large local read-ahead would still read their payloads.
        scanSubtitleExtractor(source, context, output, onProgress, streamLimit = MAX_ASS_SCAN_BYTES, localReadAhead = 4096) { seekable ->
            lunaExtractorsFactory(SubtitleParser.Factory.UNSUPPORTED, MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES,
                endTimeUs.takeIf { seekable }, subtitleOnly = true, ass = ass).createExtractors(source.uri, emptyMap())
        }
        ass.data()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal suspend fun readAssSidecar(source: PlaybackSource, uri: Uri): AssSubtitleData {
    val context = currentCoroutineContext()
    return runInterruptible(Dispatchers.IO) {
        val raw = readSubtitleSidecar(source, uri, context::ensureActive)
        val charset = when {
            raw.size >= 2 && raw[0] == 0xff.toByte() && raw[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            raw.size >= 2 && raw[0] == 0xfe.toByte() && raw[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> null
        }
        val script = if (charset == null) raw else String(raw, 2, raw.size - 2, charset).toByteArray()
        require(script.isNotEmpty() && script.size <= MAX_SUBTITLE_BYTES) { "This subtitle file could not be read" }
        AssSubtitleData(script = script)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MatroskaAssTrack(
    identity: MediaTrackIdentity,
    private val endTimeUs: Long?,
    private val onProgress: (Float?) -> Unit,
) {
    private val selectedNumber = requireNotNull(identity.id?.toLongOrNull()) { "This ASS subtitle track could not be read" }
    private var trackNumber: Long? = null
    private var codecPrivate: ByteArray? = null
    private var scale = 1.0
    private var delayNs = 0L
    private var defaultDurationNs = 0L
    private var stripping: ByteArray? = null

    private var clusterTicks: Long? = null
    private var group: AssBlockGroup? = null
    private val events = mutableListOf<AssSubtitleEvent>()
    private var eventBytes = 0L
    private var nextProgressAt = 0L

    private var attachment: AssAttachment? = null
    private val signature = ByteArray(4)
    private val fonts = mutableListOf<AssSubtitleFont>()
    private var fontBytes = 0

    fun selectTrack(
        number: Long, header: ByteArray, timeScale: Double, codecDelayNs: Long,
        defaultDurationNs: Long, strippedBytes: ByteArray?,
    ) {
        if (number != selectedNumber) return
        require(timeScale.isFinite() && timeScale > 0.0 && codecDelayNs >= 0) {
            "This ASS subtitle track could not be read"
        }
        if (trackNumber != null) {
            require(codecPrivate?.contentEquals(header) == true && scale == timeScale && delayNs == codecDelayNs &&
                this.defaultDurationNs == defaultDurationNs && stripping.contentEquals(strippedBytes)) {
                "This ASS subtitle track changed"
            }
            return
        }
        trackNumber = number
        codecPrivate = header
        scale = timeScale
        delayNs = codecDelayNs
        this.defaultDurationNs = defaultDurationNs
        stripping = strippedBytes
    }

    fun selects(track: Long): Boolean = trackNumber == track

    fun startCluster() { clusterTicks = null; group = null }
    fun clusterTimestamp(value: Long) { clusterTicks = value }
    fun startGroup() { group = AssBlockGroup() }
    fun blockDuration(ticks: Long) { group?.duration = ticks }

    fun progress(position: Long, length: Long) {
        if (length > 0 && position >= nextProgressAt) {
            nextProgressAt = position + maxOf(1L, length / 100)
            onProgress((position.toDouble() / length).toFloat().coerceIn(0f, 1f))
        }
    }

    fun block(relative: Int, timestampScaleNs: Long, bytes: ByteArray, simple: Boolean) {
        val timestamp = Math.subtractExact(Math.addExact(
            Math.multiplyExact(requireNotNull(clusterTicks), timestampScaleNs), scaledNs(relative.toLong(), timestampScaleNs)), delayNs)
        if (endTimeUs != null && Math.floorDiv(timestamp, 1000L) >= endTimeUs) return
        val prefix = stripping
        val payload = if (prefix == null || prefix.isEmpty()) bytes else prefix + bytes
        if (simple) {
            addEvent(timestamp, defaultDurationNs, payload)
        } else {
            val current = requireNotNull(group)
            require(current.payload == null) { "This ASS subtitle block could not be read" }
            current.startNs = timestamp
            current.payload = payload
        }
    }

    fun endGroup(timestampScaleNs: Long) {
        val current = group
        group = null
        val payload = current?.payload ?: return
        val duration = current.duration?.let { scaledNs(it, timestampScaleNs) } ?: defaultDurationNs
        addEvent(current.startNs, duration, payload)
    }

    private fun scaledNs(ticks: Long, timestampScaleNs: Long): Long {
        require(timestampScaleNs > 0) { "This ASS subtitle timestamp could not be read" }
        val ns = Math.multiplyExact(ticks, timestampScaleNs)
        if (scale == 1.0) return ns
        val scaled = ns * scale
        require(scaled > Long.MIN_VALUE.toDouble() && scaled < Long.MAX_VALUE.toDouble()) {
            "This ASS subtitle timestamp could not be read"
        }
        return scaled.toLong()
    }

    private fun addEvent(startNs: Long, durationNs: Long, payload: ByteArray) {
        if (durationNs <= 0) return
        require(events.size < MAX_ASS_EVENTS && payload.size <= MAX_SUBTITLE_BYTES - eventBytes) {
            "This ASS subtitle track is too large to open here"
        }
        val startMs = Math.floorDiv(startNs, NANOS_PER_MILLISECOND)
        val endNs = Math.addExact(startNs, durationNs)
        val endMs = Math.floorDiv(endNs, NANOS_PER_MILLISECOND) + if (endNs % NANOS_PER_MILLISECOND == 0L) 0 else 1
        events += AssSubtitleEvent(payload, startMs, endMs - startMs)
        eventBytes += payload.size
    }

    fun startAttachment() { attachment = AssAttachment() }

    fun attachmentName(input: ExtractorInput, length: Int) {
        val current = attachment
        if (current == null || length !in 1..4096) {
            input.skipFully(length)
            return
        }
        val bytes = ByteArray(length)
        input.readFully(bytes, 0, length)
        current.name = bytes.toString(Charsets.UTF_8)
    }

    fun attachmentData(input: ExtractorInput, length: Int) {
        val current = attachment
        if (current == null || length < signature.size) {
            input.skipFully(length)
            return
        }
        input.readFully(signature, 0, signature.size)
        if (!isSfnt(signature)) {
            input.skipFully(length - signature.size)
            return
        }
        require(current.bytes == null && fonts.size < MAX_ASS_FONTS && length <= MAX_ASS_FONT_BYTES - fontBytes) {
            "This video's subtitle fonts are too large to open here"
        }
        val bytes = ByteArray(length)
        signature.copyInto(bytes)
        input.readFully(bytes, signature.size, length - signature.size)
        current.bytes = bytes
        fontBytes += length
    }

    fun endAttachment() {
        val current = attachment
        attachment = null
        val bytes = current?.bytes ?: return
        val name = current.name?.takeIf { it.isNotBlank() && '\u0000' !in it } ?: "font-${fonts.size}"
        fonts += AssSubtitleFont(name, bytes)
    }

    fun data(): AssSubtitleData = AssSubtitleData(
        codecPrivate = requireNotNull(codecPrivate) { "This ASS subtitle track could not be read" },
        events = events.toList(),
        fonts = fonts.toList(),
    )

    private class AssBlockGroup(var startNs: Long = 0, var duration: Long? = null, var payload: ByteArray? = null)
    private class AssAttachment(var name: String? = null, var bytes: ByteArray? = null)
}

private fun isSfnt(bytes: ByteArray): Boolean {
    val magic = bytes[0].toInt().and(255).shl(24) or bytes[1].toInt().and(255).shl(16) or
        bytes[2].toInt().and(255).shl(8) or bytes[3].toInt().and(255)
    return magic == 0x00010000 || magic == 0x4f54544f || magic == 0x74746366 || magic == 0x74727565
}

private const val NANOS_PER_MILLISECOND = 1_000_000L
private const val MAX_ASS_SCAN_BYTES = 256L * 1024 * 1024
private const val MAX_ASS_EVENTS = 100_000
private const val MAX_ASS_FONTS = 128
private const val MAX_ASS_FONT_BYTES = 32 * 1024 * 1024
