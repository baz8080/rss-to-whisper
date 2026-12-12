package com.rsstowhisper.external

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

/** Frames of an mp3 cut from a longer one, and the time in the whole file of the first sample they decode to. */
class Mp3Clip(
    val bytes: ByteArray,
    val start: Double,
)

/**
 * Where each Layer III frame of an mp3 sits, timed as whisper.cpp's decoder (dr_mp3) times the whole file: from the frame
 * after a Xing/Info frame, less the LAME delay. A stretch sent alone is all whisper hears; with offset_t it hears 30 s.
 */
class Mp3Frames private constructor(
    private val path: Path,
    private val offsets: LongArray,
    private val lengths: IntArray,
    private val mainDataBegin: IntArray,
    private val mainDataBytes: IntArray,
    private val samplesPerFrame: Int,
    private val sampleRate: Int,
    private val delay: Int,
) {
    val frames: Int get() = offsets.size

    val duration: Double get() = time(offsets.size)

    /** Seconds into the whole file's decode at which [frame]'s first sample plays. */
    fun time(frame: Int): Double = (frame.toLong() * samplesPerFrame - delay).toDouble() / sampleRate

    /** The frames covering [window], and enough before it to fill the bit reservoir its first frame draws on. */
    fun clip(window: TimeWindow): Mp3Clip? {
        if (offsets.isEmpty()) return null
        val first = frameAt(window.start)
        val last = minOf(frameAt(window.end) + 1, offsets.lastIndex)
        var from = first
        var decodes = firstDecodable(from)
        while (decodes > first && from > 0) {
            from = maxOf(0, from - RESERVOIR_FRAMES)
            decodes = firstDecodable(from)
        }
        val size = (offsets[last] + lengths[last] - offsets[from]).toInt()
        val bytes = ByteArray(size)
        RandomAccessFile(path.toFile(), "r").use {
            it.seek(offsets[from])
            it.readFully(bytes)
        }
        return Mp3Clip(bytes, time(decodes))
    }

    private fun frameAt(seconds: Double): Int = ((seconds * sampleRate + delay) / samplesPerFrame).toInt().coerceIn(0, offsets.lastIndex)

    /** dr_mp3 skips a frame whose main data begins in bytes it never saw, and keeps them for the next one. */
    private fun firstDecodable(from: Int): Int {
        var reservoir = 0
        for (i in from until offsets.size) {
            if (reservoir >= mainDataBegin[i]) return i
            reservoir = minOf(MAX_RESERVOIR_BYTES, reservoir + mainDataBytes[i])
        }
        return offsets.lastIndex
    }

    private class Header(
        val version: Int,
        val sampleRate: Int,
        val samples: Int,
        val length: Int,
        val sideInfoStart: Int,
        val sideInfoLength: Int,
    ) {
        val mpeg1: Boolean get() = version == MPEG1
    }

    companion object {
        private const val MPEG1 = 3
        private const val MAX_RESERVOIR_BYTES = 511
        private const val RESERVOIR_FRAMES = 8
        private val BITRATES_V1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        private val BITRATES_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        private val RATES = intArrayOf(44100, 48000, 32000)

        /** Null for anything but a Layer III stream of one sample rate throughout: those go up whole, with offset_t. */
        fun of(path: Path): Mp3Frames? = runCatching { parse(path, Files.readAllBytes(path)) }.getOrNull()

        internal fun parse(
            path: Path,
            bytes: ByteArray,
        ): Mp3Frames? {
            val offsets = ArrayList<Long>()
            val lengths = ArrayList<Int>()
            val begins = ArrayList<Int>()
            val mains = ArrayList<Int>()
            var stream: Header? = null
            var delay = 0
            var position = id3End(bytes)
            while (position + 4 <= bytes.size) {
                val frame = header(bytes, position)
                val next = frame?.let { header(bytes, position + it.length) }
                val chained =
                    frame != null &&
                        (position + frame.length == bytes.size || (next != null && next.sampleRate == frame.sampleRate))
                if (frame == null ||
                    !chained ||
                    (stream == null && next?.let { header(bytes, position + frame.length + it.length) } == null)
                ) {
                    position++
                    continue
                }
                if (stream == null) {
                    stream = frame
                    val lame = infoFrameDelay(bytes, position, frame)
                    if (lame != null) {
                        delay = lame
                        position += frame.length
                        continue
                    }
                } else if (frame.sampleRate != stream.sampleRate || frame.version != stream.version) {
                    return null
                }
                val side = position + frame.sideInfoStart
                offsets += position.toLong()
                lengths += frame.length
                begins += if (frame.mpeg1) ((u(bytes, side) shl 1) or (u(bytes, side + 1) shr 7)) else u(bytes, side)
                mains += frame.length - frame.sideInfoStart - frame.sideInfoLength
                position += frame.length
            }
            if (stream == null || offsets.isEmpty()) return null
            return Mp3Frames(
                path,
                offsets.toLongArray(),
                lengths.toIntArray(),
                begins.toIntArray(),
                mains.toIntArray(),
                stream.samples,
                stream.sampleRate,
                delay,
            )
        }

        private fun u(
            bytes: ByteArray,
            index: Int,
        ) = bytes[index].toInt() and 0xFF

        private fun id3End(bytes: ByteArray): Int {
            if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return 0
            val size = (u(bytes, 6) shl 21) or (u(bytes, 7) shl 14) or (u(bytes, 8) shl 7) or u(bytes, 9)
            val footer = if (u(bytes, 5) and 0x10 != 0) 10 else 0
            return 10 + size + footer
        }

        private fun header(
            bytes: ByteArray,
            position: Int,
        ): Header? {
            if (position < 0 || position + 4 > bytes.size) return null
            val b1 = u(bytes, position + 1)
            val b2 = u(bytes, position + 2)
            val b3 = u(bytes, position + 3)
            if (u(bytes, position) != 0xFF || b1 and 0xE0 != 0xE0) return null
            val version = (b1 shr 3) and 3
            val layer = (b1 shr 1) and 3
            val bitrateIndex = (b2 shr 4) and 0xF
            val rateIndex = (b2 shr 2) and 3
            if (version == 1 || layer != 1 || bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) return null
            val mpeg1 = version == MPEG1
            val bitrate = (if (mpeg1) BITRATES_V1 else BITRATES_V2)[bitrateIndex] * 1000
            val rate =
                RATES[rateIndex] / (
                    if (mpeg1) {
                        1
                    } else if (version == 2) {
                        2
                    } else {
                        4
                    }
                )
            val samples = if (mpeg1) 1152 else 576
            val length = samples / 8 * bitrate / rate + ((b2 shr 1) and 1)
            val mono = (b3 shr 6) and 3 == 3
            val sideInfo = if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
            val sideStart = 4 + if (b1 and 1 == 0) 2 else 0
            if (length < sideStart + sideInfo) return null
            return Header(version, rate, samples, length, sideStart, sideInfo)
        }

        /** The delay dr_mp3 trims when the first frame is a Xing/Info frame, which it also skips; null if it is not one. */
        private fun infoFrameDelay(
            bytes: ByteArray,
            position: Int,
            frameHeader: Header,
        ): Int? {
            val tag = position + frameHeader.sideInfoStart + frameHeader.sideInfoLength
            if (tag + 8 > position + frameHeader.length) return null
            val name = String(bytes, tag, 4, Charsets.ISO_8859_1)
            if (name != "Xing" && name != "Info") return null
            val flags = u(bytes, tag + 7)
            var cursor = tag + 8
            if (flags and 1 != 0) cursor += 4
            if (flags and 2 != 0) cursor += 4
            if (flags and 4 != 0) cursor += 100
            if (flags and 8 != 0) cursor += 4
            if (cursor >= position + frameHeader.length || u(bytes, cursor) == 0) return 0
            cursor += 21
            if (cursor - position + 14 >= frameHeader.length) return 0
            return ((u(bytes, cursor) shl 4) or (u(bytes, cursor + 1) shr 4)) + 529
        }
    }
}
