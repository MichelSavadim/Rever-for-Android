package com.rever.reader

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** Joins paragraph MP3 frames without transcoding. */
object Mp3Joiner {
    private val mpeg1Rates = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val mpeg2Rates = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    private val baseSampleRates = intArrayOf(44100, 48000, 32000)

    fun join(parts: List<File>, output: File, cancelled: () -> Boolean = { false }) {
        require(parts.isNotEmpty()) { "Não há áudio no intervalo selecionado." }
        output.parentFile?.mkdirs()
        val partial = File(output.parentFile, "${output.name}.part")
        try {
            FileOutputStream(partial).use { result ->
                val buffer = ByteArray(64 * 1024)
                for (part in parts) {
                    if (cancelled()) throw ExportCancelled()
                    RandomAccessFile(part, "r").use { input ->
                        val start = audioStart(input, part.name)
                        val end = input.length().let { length ->
                            if (length - start >= 128 && input.hasMarker(length - 128, "TAG")) length - 128
                            else length
                        }
                        require(end > start) { "Trecho MP3 vazio: ${part.name}" }
                        input.seek(start)
                        var remaining = end - start
                        while (remaining > 0) {
                            if (cancelled()) throw ExportCancelled()
                            val count = minOf(remaining, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, count)
                            result.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
                result.fd.sync()
            }
            if (cancelled()) throw ExportCancelled()
            check(partial.renameTo(output)) { "Não foi possível publicar o MP3 completo." }
        } finally {
            partial.delete()
        }
    }

    private fun audioStart(input: RandomAccessFile, name: String): Long {
        var start = 0L
        while (input.length() - start >= 10 && input.hasMarker(start, "ID3")) {
            input.seek(start + 5)
            val footer = if (input.readUnsignedByte() and 0x10 != 0) 10 else 0
            var tagSize = 0L
            repeat(4) {
                val byte = input.readUnsignedByte()
                require(byte < 128) { "Metadados MP3 inválidos: $name" }
                tagSize = (tagSize shl 7) or byte.toLong()
            }
            start += 10 + tagSize + footer
        }
        require(input.length() - start >= 4) { "Trecho MP3 inválido: $name" }
        input.seek(start)
        val header = input.readInt()
        val version = (header ushr 19) and 3
        val layer = (header ushr 17) and 3
        val rate = (header ushr 12) and 15
        val sample = (header ushr 10) and 3
        require(header ushr 21 == 0x7ff && version != 1 && layer == 1 && rate in 1..14 && sample < 3) {
            "Trecho MP3 inválido: $name"
        }
        val mpeg1 = version == 3
        val sampleRate = baseSampleRates[sample] shr if (mpeg1) 0 else if (version == 2) 1 else 2
        val bitrate = (if (mpeg1) mpeg1Rates else mpeg2Rates)[rate]
        val frameSize = (if (mpeg1) 144_000 else 72_000) * bitrate / sampleRate + ((header ushr 9) and 1)
        val mono = (header ushr 6) and 3 == 3
        val sideInfo = if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        val crc = if ((header ushr 16) and 1 == 0) 2 else 0
        val marker = 4 + crc + sideInfo
        // A per-paragraph seek header describes only that paragraph, never the joined output.
        val seekHeader = marker + 4 <= frameSize &&
            (input.hasMarker(start + marker, "Xing") || input.hasMarker(start + marker, "Info"))
        val vbri = frameSize >= 40 && input.hasMarker(start + 36, "VBRI")
        return if (seekHeader || vbri) start + frameSize else start
    }

    private fun RandomAccessFile.hasMarker(offset: Long, marker: String): Boolean {
        if (offset + marker.length > length()) return false
        seek(offset)
        return marker.all { readUnsignedByte() == it.code }
    }
}

class ExportCancelled : Exception()
