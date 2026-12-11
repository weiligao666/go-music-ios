package com.gomusicdl.shared.data

import com.gomusicdl.shared.platform.ByteEncoding
import com.gomusicdl.shared.platform.KmpFile
import okio.Buffer
import okio.FileHandle

data class AudioTagMetadata(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val lyrics: String = "",
    val coverBytes: ByteArray? = null,
    val coverMime: String = "image/jpeg",
)

/**
 * Pure-Kotlin multiplatform streaming audio metadata embedder & embedded lyrics reader supporting:
 * - MP3: ID3v2.3 (TIT2, TPE1, TALB, USLT, APIC front cover)
 * - FLAC: VORBIS_COMMENT (TITLE, ARTIST, ALBUM, LYRICS) + METADATA_BLOCK_PICTURE
 * - M4A / MP4: moov -> udta -> meta -> ilst (©nam, ©ART, ©alb, ©lyr, covr) with stco/co64 adjustment
 *
 * Audio payloads are always stream-copied in fixed 64 KB chunks via Okio to avoid OOM on Hi-Res/Master files.
 */
object AudioMetadataTagger {

    private const val COPY_BUF_SIZE = 64 * 1024
    private const val MAX_FLAC_BLOCK_SIZE = 0x00FFFFFF // 16,777,215 bytes (24-bit)
    private const val MAX_MOOV_SIZE = 16 * 1024 * 1024L

    fun detectImageMime(bytes: ByteArray?): String {
        if (bytes == null || bytes.size < 4) return "image/jpeg"
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "image/jpeg"
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte()
        ) return "image/webp"
        return "image/jpeg"
    }

    fun embedMetadata(
        inputPath: String,
        outputPath: String,
        ext: String,
        meta: AudioTagMetadata,
    ): Boolean = embedMetadata(KmpFile(inputPath), KmpFile(outputPath), ext, meta)

    /**
     * Embeds metadata from [inputFile] into [outputFile].
     * Returns true if metadata was successfully written; false if unsupported format or fallback copy occurred.
     */
    fun embedMetadata(
        inputFile: KmpFile,
        outputFile: KmpFile,
        ext: String,
        meta: AudioTagMetadata,
    ): Boolean {
        if (!inputFile.exists() || inputFile.length() == 0L) return false
        val normalized = ext.trim().lowercase()
        val ok = runCatching {
            when (normalized) {
                "mp3" -> tagMp3(inputFile, outputFile, meta)
                "flac" -> tagFlac(inputFile, outputFile, meta)
                "m4a", "mp4" -> tagM4a(inputFile, outputFile, meta)
                else -> false
            }
        }.getOrDefault(false)

        if (!ok) {
            outputFile.delete()
            streamCopy(inputFile, outputFile)
        }
        return ok
    }

    // ==================== MP3 (ID3v2.3) ====================

    private fun tagMp3(inputFile: KmpFile, outputFile: KmpFile, meta: AudioTagMetadata): Boolean {
        val frames = Buffer()
        if (meta.title.isNotBlank()) writeId3TextFrame(frames, "TIT2", meta.title)
        if (meta.artist.isNotBlank()) writeId3TextFrame(frames, "TPE1", meta.artist)
        if (meta.album.isNotBlank()) writeId3TextFrame(frames, "TALB", meta.album)
        if (meta.lyrics.isNotBlank()) writeId3UsltFrame(frames, meta.lyrics)
        val cover = meta.coverBytes
        if (cover != null && cover.isNotEmpty() && cover.size <= 8 * 1024 * 1024) {
            writeId3ApicFrame(frames, cover, meta.coverMime.ifBlank { detectImageMime(cover) })
        }
        val frameBytes = frames.readByteArray()
        if (frameBytes.isEmpty()) return false

        val audioStartOffset = detectExistingId3v2Size(inputFile)

        outputFile.useSink { out ->
            out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0))
            out.write(encodeSyncSafe(frameBytes.size))
            out.write(frameBytes)

            inputFile.useSource { inp ->
                if (audioStartOffset > 0L) inp.skip(audioStartOffset)
                val buf = ByteArray(COPY_BUF_SIZE)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        return true
    }

    private fun detectExistingId3v2Size(file: KmpFile): Long {
        val len = file.length()
        if (len < 10L) return 0L
        return file.useReadOnlyHandle { handle ->
            val hdr = readAt(handle, 0L, 10) ?: return@useReadOnlyHandle 0L
            if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) {
                return@useReadOnlyHandle 0L
            }
            val flags = hdr[5].toInt() and 0xFF
            val size = decodeSyncSafe(hdr, 6).toLong()
            val footer = if ((flags and 0x10) != 0) 10L else 0L
            val total = 10L + size + footer
            if (total in 10L until len) total else 0L
        }
    }

    private fun writeId3TextFrame(out: Buffer, frameId: String, text: String) {
        val textBytes = ByteEncoding.encodeUtf16Le(text)
        val payloadSize = 1 + 2 + textBytes.size
        out.write(ByteEncoding.encodeAscii(frameId))
        out.write(u32BE(payloadSize))
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(1) // UTF-16 with BOM
        out.writeByte(0xFF)
        out.writeByte(0xFE)
        out.write(textBytes)
    }

    private fun writeId3UsltFrame(out: Buffer, lyrics: String) {
        val textBytes = ByteEncoding.encodeUtf16Le(lyrics)
        val payloadSize = 1 + 3 + 4 + 2 + textBytes.size
        out.write(ByteEncoding.encodeAscii("USLT"))
        out.write(u32BE(payloadSize))
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(1) // UTF-16 with BOM
        out.write(ByteEncoding.encodeAscii("eng"))
        out.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00)) // empty descriptor
        out.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) // lyrics BOM
        out.write(textBytes)
    }

    private fun writeId3ApicFrame(out: Buffer, imageBytes: ByteArray, mime: String) {
        val mimeBytes = ByteEncoding.encodeIso88591(mime)
        val payloadSize = 1 + mimeBytes.size + 1 + 1 + 1 + imageBytes.size
        out.write(ByteEncoding.encodeAscii("APIC"))
        out.write(u32BE(payloadSize))
        out.writeByte(0)
        out.writeByte(0)
        out.writeByte(0) // ISO-8859-1
        out.write(mimeBytes)
        out.writeByte(0) // MIME terminator
        out.writeByte(3) // Front Cover
        out.writeByte(0) // Empty description terminator
        out.write(imageBytes)
    }

    private fun encodeSyncSafe(v: Int): ByteArray = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(),
        ((v ushr 14) and 0x7F).toByte(),
        ((v ushr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte(),
    )

    private fun decodeSyncSafe(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0x7F) shl 21) or
            ((buf[off + 1].toInt() and 0x7F) shl 14) or
            ((buf[off + 2].toInt() and 0x7F) shl 7) or
            (buf[off + 3].toInt() and 0x7F)

    // ==================== FLAC (Vorbis Comment + Picture) ====================

    private data class FlacMetaBlock(val type: Int, val data: ByteArray)

    private fun tagFlac(inputFile: KmpFile, outputFile: KmpFile, meta: AudioTagMetadata): Boolean {
        val keptBlocks = mutableListOf<FlacMetaBlock>()
        var audioStartOffset = -1L

        inputFile.useReadOnlyHandle { handle ->
            val totalSize = handle.size()
            if (totalSize < 42L) return false
            val magic = readAt(handle, 0L, 4) ?: return false
            if (magic[0] != 'f'.code.toByte() || magic[1] != 'L'.code.toByte() ||
                magic[2] != 'a'.code.toByte() || magic[3] != 'C'.code.toByte()
            ) {
                return false
            }

            val hasNewCover = meta.coverBytes != null && meta.coverBytes.isNotEmpty()
            var pos = 4L
            var isLast = false
            while (!isLast) {
                val hdr = readAt(handle, pos, 4) ?: return false
                pos += 4L
                val b0 = hdr[0].toInt() and 0xFF
                isLast = (b0 and 0x80) != 0
                val blockType = b0 and 0x7F
                val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockType == 127 || pos + blockLen > totalSize) return false

                val dropBlock = blockType == 4 || // always rebuild VORBIS_COMMENT
                    blockType == 1 || // drop old PADDING
                    (blockType == 6 && hasNewCover) // replace PICTURE only when we have cover

                if (!dropBlock) {
                    val data = if (blockLen == 0) ByteArray(0) else (readAt(handle, pos, blockLen) ?: return false)
                    keptBlocks.add(FlacMetaBlock(blockType, data))
                }
                pos += blockLen
            }
            audioStartOffset = pos
        }

        if (audioStartOffset <= 4L || keptBlocks.none { it.type == 0 }) return false

        val vorbisBytes = buildVorbisCommentBlock(meta)
        if (vorbisBytes.size <= MAX_FLAC_BLOCK_SIZE) {
            keptBlocks.add(FlacMetaBlock(4, vorbisBytes))
        }

        val cover = meta.coverBytes
        if (cover != null && cover.isNotEmpty()) {
            val picBytes = buildFlacPictureBlock(cover, meta.coverMime.ifBlank { detectImageMime(cover) })
            if (picBytes.size <= MAX_FLAC_BLOCK_SIZE) {
                keptBlocks.add(FlacMetaBlock(6, picBytes))
            }
        }

        val streamInfoIdx = keptBlocks.indexOfFirst { it.type == 0 }
        if (streamInfoIdx > 0) {
            val si = keptBlocks.removeAt(streamInfoIdx)
            keptBlocks.add(0, si)
        }

        outputFile.useSink { out ->
            out.write(ByteEncoding.encodeAscii("fLaC"))
            keptBlocks.forEachIndexed { idx, block ->
                val lastFlag = if (idx == keptBlocks.lastIndex) 0x80 else 0x00
                val len = block.data.size
                out.writeByte(lastFlag or (block.type and 0x7F))
                out.writeByte((len ushr 16) and 0xFF)
                out.writeByte((len ushr 8) and 0xFF)
                out.writeByte(len and 0xFF)
                out.write(block.data)
            }
            inputFile.useSource { inp ->
                if (audioStartOffset > 0L) inp.skip(audioStartOffset)
                val buf = ByteArray(COPY_BUF_SIZE)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        return true
    }

    private fun buildVorbisCommentBlock(meta: AudioTagMetadata): ByteArray {
        val comments = mutableListOf<String>()
        if (meta.title.isNotBlank()) comments.add("TITLE=${meta.title}")
        if (meta.artist.isNotBlank()) comments.add("ARTIST=${meta.artist}")
        if (meta.album.isNotBlank()) comments.add("ALBUM=${meta.album}")
        if (meta.lyrics.isNotBlank()) comments.add("LYRICS=${meta.lyrics}")

        val out = Buffer()
        val vendor = "GoMusicDL Core".encodeToByteArray()
        out.write(u32LE(vendor.size))
        out.write(vendor)
        out.write(u32LE(comments.size))
        for (c in comments) {
            val b = c.encodeToByteArray()
            out.write(u32LE(b.size))
            out.write(b)
        }
        return out.readByteArray()
    }

    private fun buildFlacPictureBlock(imageBytes: ByteArray, mime: String): ByteArray {
        val mimeBytes = ByteEncoding.encodeAscii(mime)
        val out = Buffer()
        out.write(u32BE(3)) // Picture type 3 = Front Cover
        out.write(u32BE(mimeBytes.size))
        out.write(mimeBytes)
        out.write(u32BE(0)) // Description length = 0
        out.write(u32BE(0)) // Width
        out.write(u32BE(0)) // Height
        out.write(u32BE(0)) // Color depth
        out.write(u32BE(0)) // Indexed colors
        out.write(u32BE(imageBytes.size))
        out.write(imageBytes)
        return out.readByteArray()
    }

    // ==================== M4A / MP4 (iTunes ilst atoms) ====================

    private data class TopMp4Box(val type: String, val offset: Long, val headerSize: Int, val size: Long)

    private fun tagM4a(inputFile: KmpFile, outputFile: KmpFile, meta: AudioTagMetadata): Boolean {
        val fileLen = inputFile.length()
        if (fileLen < 16L) return false

        val topBoxes = mutableListOf<TopMp4Box>()
        var oldMoovBytes: ByteArray? = null

        inputFile.useReadOnlyHandle { handle ->
            var ptr = 0L
            while (ptr + 8L <= fileLen) {
                val hdr = readAt(handle, ptr, 8) ?: return false
                var sz = readU32BE(hdr, 0)
                val type = ByteEncoding.decodeIso88591(hdr, 4, 4)
                var hdrSize = 8
                if (sz == 1L && ptr + 16L <= fileLen) {
                    val extSz = readAt(handle, ptr + 8L, 8) ?: return false
                    sz = readI64BE(extSz, 0)
                    hdrSize = 16
                } else if (sz == 0L) {
                    sz = fileLen - ptr
                }
                if (sz < hdrSize || ptr + sz > fileLen) return false
                topBoxes.add(TopMp4Box(type, ptr, hdrSize, sz))
                ptr += sz
            }

            if (topBoxes.none { it.type == "ftyp" }) return false
            if (topBoxes.any { it.type == "moof" }) return false
            val moov = topBoxes.firstOrNull { it.type == "moov" } ?: return false
            if (moov.size > MAX_MOOV_SIZE || moov.size < 8L) return false
            oldMoovBytes = readAt(handle, moov.offset, moov.size.toInt()) ?: return false
        }

        val moov = topBoxes.firstOrNull { it.type == "moov" } ?: return false
        val mdat = topBoxes.firstOrNull { it.type == "mdat" } ?: return false
        val rawMoov = oldMoovBytes ?: return false

        val newUdta = buildMp4UdtaBox(meta)
        val newMoov = rebuildMoovWithUdta(rawMoov, moov.headerSize, newUdta) ?: return false
        val delta = newMoov.size.toLong() - moov.size

        if (moov.offset < mdat.offset && delta != 0L) {
            if (!patchChunkOffsetsInMoov(newMoov, 8, newMoov.size, mdat.offset, delta)) {
                return false
            }
        }

        outputFile.useSink { out ->
            inputFile.useReadOnlyHandle { handle ->
                val buf = ByteArray(COPY_BUF_SIZE)
                for (box in topBoxes) {
                    if (box.type == "moov" && box.offset == moov.offset) {
                        out.write(newMoov)
                    } else {
                        var pos = box.offset
                        var remaining = box.size
                        while (remaining > 0L) {
                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                            val n = handle.read(pos, buf, 0, toRead)
                            if (n <= 0) return false
                            out.write(buf, 0, n)
                            pos += n
                            remaining -= n
                        }
                    }
                }
            }
        }
        return true
    }

    private fun buildMp4UdtaBox(meta: AudioTagMetadata): ByteArray {
        val ilstBody = Buffer()
        if (meta.title.isNotBlank()) ilstBody.write(mp4ItunesTextItem(byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte()), meta.title))
        if (meta.artist.isNotBlank()) ilstBody.write(mp4ItunesTextItem(byteArrayOf(0xA9.toByte(), 'A'.code.toByte(), 'R'.code.toByte(), 'T'.code.toByte()), meta.artist))
        if (meta.album.isNotBlank()) ilstBody.write(mp4ItunesTextItem(byteArrayOf(0xA9.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 'b'.code.toByte()), meta.album))
        if (meta.lyrics.isNotBlank()) ilstBody.write(mp4ItunesTextItem(byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte()), meta.lyrics))
        val cover = meta.coverBytes
        if (cover != null && cover.isNotEmpty() && cover.size <= 8 * 1024 * 1024) {
            val mime = meta.coverMime.ifBlank { detectImageMime(cover) }
            val typeFlag = if (mime.contains("png", ignoreCase = true)) 14 else 13
            val dataPayload = Buffer().apply {
                write(u32BE(typeFlag))
                write(u32BE(0))
                write(cover)
            }.readByteArray()
            val dataBox = wrapMp4Box(ByteEncoding.encodeAscii("data"), dataPayload)
            ilstBody.write(wrapMp4Box(ByteEncoding.encodeAscii("covr"), dataBox))
        }

        val ilstBox = wrapMp4Box(ByteEncoding.encodeAscii("ilst"), ilstBody.readByteArray())

        val hdlrPayload = Buffer().apply {
            write(u32BE(0))
            write(u32BE(0))
            write(ByteEncoding.encodeAscii("mdir"))
            write(ByteEncoding.encodeAscii("appl"))
            write(u32BE(0))
            write(u32BE(0))
            writeByte(0)
        }.readByteArray()
        val hdlrBox = wrapMp4Box(ByteEncoding.encodeAscii("hdlr"), hdlrPayload)

        val metaPayload = Buffer().apply {
            write(u32BE(0))
            write(hdlrBox)
            write(ilstBox)
        }.readByteArray()
        val metaBox = wrapMp4Box(ByteEncoding.encodeAscii("meta"), metaPayload)
        return wrapMp4Box(ByteEncoding.encodeAscii("udta"), metaBox)
    }

    private fun mp4ItunesTextItem(atomType: ByteArray, text: String): ByteArray {
        val utf8 = text.encodeToByteArray()
        val dataPayload = Buffer().apply {
            write(u32BE(1))
            write(u32BE(0))
            write(utf8)
        }.readByteArray()
        val dataBox = wrapMp4Box(ByteEncoding.encodeAscii("data"), dataPayload)
        return wrapMp4Box(atomType, dataBox)
    }

    private fun wrapMp4Box(type4: ByteArray, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        u32BE(total).copyInto(out, 0, 0, 4)
        type4.copyInto(out, 4, 0, 4)
        payload.copyInto(out, 8, 0, payload.size)
        return out
    }

    private fun rebuildMoovWithUdta(oldMoov: ByteArray, headerSize: Int, newUdta: ByteArray): ByteArray? {
        val body = Buffer()
        var ptr = headerSize
        while (ptr + 8 <= oldMoov.size) {
            var sz = readU32BE(oldMoov, ptr)
            val type = ByteEncoding.decodeIso88591(oldMoov, ptr + 4, 4)
            var hdr = 8
            if (sz == 1L && ptr + 16 <= oldMoov.size) {
                sz = readI64BE(oldMoov, ptr + 8)
                hdr = 16
            } else if (sz == 0L) {
                sz = (oldMoov.size - ptr).toLong()
            }
            if (sz < hdr || ptr + sz > oldMoov.size) return null
            if (type != "udta") {
                body.write(oldMoov, ptr, sz.toInt())
            }
            ptr += sz.toInt()
        }
        body.write(newUdta)
        return wrapMp4Box(ByteEncoding.encodeAscii("moov"), body.readByteArray())
    }

    private fun patchChunkOffsetsInMoov(
        moov: ByteArray,
        start: Int,
        end: Int,
        minOffsetToShift: Long,
        delta: Long,
    ): Boolean {
        var ptr = start
        while (ptr + 8 <= end) {
            var sz = readU32BE(moov, ptr)
            val type = ByteEncoding.decodeIso88591(moov, ptr + 4, 4)
            var hdr = 8
            if (sz == 1L && ptr + 16 <= end) {
                sz = readI64BE(moov, ptr + 8)
                hdr = 16
            } else if (sz == 0L) {
                sz = (end - ptr).toLong()
            }
            if (sz < hdr || ptr + sz > end) return false
            val boxStart = ptr + hdr
            val boxEnd = ptr + sz.toInt()

            when (type) {
                "trak", "mdia", "minf", "stbl" -> {
                    if (!patchChunkOffsetsInMoov(moov, boxStart, boxEnd, minOffsetToShift, delta)) {
                        return false
                    }
                }
                "stco" -> {
                    if (boxStart + 8 > boxEnd) return false
                    val count = readU32BE(moov, boxStart + 4).toInt()
                    var entryPtr = boxStart + 8
                    for (i in 0 until count) {
                        if (entryPtr + 4 > boxEnd) return false
                        val oldOff = readU32BE(moov, entryPtr)
                        if (oldOff >= minOffsetToShift) {
                            val newOff = oldOff + delta
                            if (newOff < 0 || newOff > 0xFFFFFFFFL) return false
                            writeU32BE(moov, entryPtr, newOff)
                        }
                        entryPtr += 4
                    }
                }
                "co64" -> {
                    if (boxStart + 8 > boxEnd) return false
                    val count = readU32BE(moov, boxStart + 4).toInt()
                    var entryPtr = boxStart + 8
                    for (i in 0 until count) {
                        if (entryPtr + 8 > boxEnd) return false
                        val oldOff = readI64BE(moov, entryPtr)
                        if (oldOff >= minOffsetToShift) {
                            val newOff = oldOff + delta
                            if (newOff < 0) return false
                            writeI64BE(moov, entryPtr, newOff)
                        }
                        entryPtr += 8
                    }
                }
            }
            ptr = boxEnd
        }
        return true
    }

    // ==================== Byte & Stream Helpers ====================

    private fun u32BE(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun u32LE(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )

    private fun readU32BE(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)

    private fun readI64BE(buf: ByteArray, off: Int): Long =
        (readU32BE(buf, off) shl 32) or readU32BE(buf, off + 4)

    private fun writeU32BE(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }

    private fun writeI64BE(buf: ByteArray, off: Int, value: Long) {
        writeU32BE(buf, off, value ushr 32)
        writeU32BE(buf, off + 4, value and 0xFFFFFFFFL)
    }

    fun streamCopy(src: KmpFile, dst: KmpFile) {
        src.useSource { inp ->
            dst.useSink { out ->
                val buf = ByteArray(COPY_BUF_SIZE)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    // ==================== Embedded Lyrics Reader (MP3 / FLAC / M4A) ====================

    private const val MAX_LYRIC_FRAME_BYTES = 512 * 1024

    fun extractEmbeddedLyrics(filePath: String, extHint: String = ""): String? =
        extractEmbeddedLyrics(KmpFile(filePath), extHint)

    /**
     * Extracts embedded lyrics from a local [KmpFile] (MP3 ID3v2 USLT/TXXX, FLAC VORBIS_COMMENT,
     * or M4A/MP4 ©lyr atom) without loading large cover art or audio payloads into memory.
     */
    fun extractEmbeddedLyrics(file: KmpFile, extHint: String = ""): String? {
        if (!file.exists() || file.length() < 16L) return null
        return runCatching {
            file.useReadOnlyHandle { handle ->
                extractEmbeddedLyricsFromHandle(handle, extHint.ifBlank { file.extension })
            }
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractEmbeddedLyricsFromHandle(handle: FileHandle, extHint: String): String? {
        val fileLen = handle.size()
        if (fileLen < 16L) return null
        val head = readAt(handle, 0L, 12) ?: return null
        val magic4 = ByteEncoding.decodeIso88591(head, 0, 4)
        val boxType4 = ByteEncoding.decodeIso88591(head, 4, 4)
        val normExt = extHint.trim().lowercase()

        return when {
            magic4.startsWith("ID3") -> readMp3Lyrics(handle, fileLen)
            magic4 == "fLaC" -> readFlacLyrics(handle, fileLen)
            boxType4 == "ftyp" || normExt == "m4a" || normExt == "mp4" -> readM4aLyrics(handle, fileLen)
            normExt == "flac" -> readFlacLyrics(handle, fileLen)
            normExt == "mp3" -> readMp3Lyrics(handle, fileLen)
            else -> null
        }
    }

    private fun readAt(handle: FileHandle, offset: Long, len: Int): ByteArray? {
        if (offset < 0L || len <= 0 || offset + len > handle.size()) return null
        val out = ByteArray(len)
        var readTotal = 0
        while (readTotal < len) {
            val n = handle.read(offset + readTotal, out, readTotal, len - readTotal)
            if (n <= 0) return null
            readTotal += n
        }
        return out
    }

    private fun readMp3Lyrics(handle: FileHandle, fileLen: Long): String? {
        val hdr = readAt(handle, 0L, 10) ?: return null
        if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) return null
        val versionMajor = hdr[3].toInt() and 0xFF
        val flags = hdr[5].toInt() and 0xFF
        val tagSize = decodeSyncSafe(hdr, 6).toLong()
        val tagEnd = minOf(10L + tagSize, fileLen)
        var pos = 10L

        if ((flags and 0x40) != 0 && pos + 4L <= tagEnd) {
            val extHdr = readAt(handle, pos, 4) ?: return null
            val extSize = if (versionMajor == 4) decodeSyncSafe(extHdr, 0).toLong() else readU32BE(extHdr, 0)
            pos += if (versionMajor == 4) extSize else (4L + extSize)
        }

        var txxxFallback: String? = null
        while (pos < tagEnd) {
            if (versionMajor == 2) {
                if (pos + 6L > tagEnd) break
                val fh = readAt(handle, pos, 6) ?: break
                if (fh[0] == 0.toByte()) break
                val frameId = ByteEncoding.decodeIso88591(fh, 0, 3)
                val frameSize = ((fh[3].toInt() and 0xFF) shl 16) or
                    ((fh[4].toInt() and 0xFF) shl 8) or
                    (fh[5].toInt() and 0xFF)
                pos += 6L
                if (frameSize <= 0 || pos + frameSize > tagEnd) break
                if (frameId == "ULT" && frameSize <= MAX_LYRIC_FRAME_BYTES) {
                    val payload = readAt(handle, pos, frameSize) ?: break
                    decodeUsltPayload(payload)?.let { return it }
                }
                pos += frameSize
            } else {
                if (pos + 10L > tagEnd) break
                val fh = readAt(handle, pos, 10) ?: break
                if (fh[0] == 0.toByte()) break
                val frameId = ByteEncoding.decodeIso88591(fh, 0, 4)
                val frameSize = if (versionMajor == 4) decodeSyncSafe(fh, 4) else readU32BE(fh, 4).toInt()
                pos += 10L
                if (frameSize <= 0 || pos + frameSize > tagEnd) break
                if (frameId == "USLT" && frameSize <= MAX_LYRIC_FRAME_BYTES) {
                    val payload = readAt(handle, pos, frameSize) ?: break
                    decodeUsltPayload(payload)?.let { return it }
                } else if (frameId == "TXXX" && txxxFallback == null && frameSize <= MAX_LYRIC_FRAME_BYTES) {
                    val payload = readAt(handle, pos, frameSize) ?: break
                    decodeTxxxLyricsPayload(payload)?.let { txxxFallback = it }
                }
                pos += frameSize
            }
        }
        return txxxFallback
    }

    private fun decodeUsltPayload(payload: ByteArray): String? {
        if (payload.size < 5) return null
        val encoding = payload[0].toInt() and 0xFF
        val descStart = 4
        val textStart = findNullTerminatorEnd(payload, descStart, isUtf16 = (encoding == 1 || encoding == 2))
        if (textStart >= payload.size) return null
        return decodeId3Text(payload, textStart, payload.size - textStart, encoding)
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun decodeTxxxLyricsPayload(payload: ByteArray): String? {
        if (payload.size < 3) return null
        val encoding = payload[0].toInt() and 0xFF
        val isUtf16 = (encoding == 1 || encoding == 2)
        val valueStart = findNullTerminatorEnd(payload, 1, isUtf16)
        val nullWidth = if (isUtf16) 2 else 1
        val descLen = (valueStart - nullWidth - 1).coerceAtLeast(0)
        val desc = decodeId3Text(payload, 1, descLen, encoding).trim().uppercase()
        if (desc !in setOf("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS", "LYRIC")) return null
        if (valueStart >= payload.size) return null
        return decodeId3Text(payload, valueStart, payload.size - valueStart, encoding)
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun findNullTerminatorEnd(buf: ByteArray, start: Int, isUtf16: Boolean): Int {
        var i = start
        if (isUtf16) {
            while (i + 1 < buf.size) {
                if (buf[i] == 0.toByte() && buf[i + 1] == 0.toByte()) return i + 2
                i += 2
            }
        } else {
            while (i < buf.size) {
                if (buf[i] == 0.toByte()) return i + 1
                i++
            }
        }
        return buf.size
    }

    private fun decodeId3Text(buf: ByteArray, offset: Int, len: Int, encoding: Int): String {
        if (len <= 0 || offset < 0 || offset + len > buf.size) return ""
        val raw = when (encoding) {
            0 -> ByteEncoding.decodeIso88591(buf, offset, len)
            1 -> {
                when {
                    len >= 2 && buf[offset] == 0xFF.toByte() && buf[offset + 1] == 0xFE.toByte() ->
                        ByteEncoding.decodeUtf16Le(buf, offset + 2, len - 2)
                    len >= 2 && buf[offset] == 0xFE.toByte() && buf[offset + 1] == 0xFF.toByte() ->
                        ByteEncoding.decodeUtf16Be(buf, offset + 2, len - 2)
                    else -> ByteEncoding.decodeUtf16Le(buf, offset, len)
                }
            }
            2 -> ByteEncoding.decodeUtf16Be(buf, offset, len)
            3 -> buf.decodeToString(offset, offset + len)
            else -> buf.decodeToString(offset, offset + len)
        }
        return raw.trimEnd('\u0000')
    }

    private fun readFlacLyrics(handle: FileHandle, fileLen: Long): String? {
        val magic = readAt(handle, 0L, 4) ?: return null
        if (ByteEncoding.decodeIso88591(magic) != "fLaC") return null
        var pos = 4L
        var isLast = false
        while (!isLast && pos + 4L <= fileLen) {
            val hdr = readAt(handle, pos, 4) ?: break
            pos += 4L
            val b0 = hdr[0].toInt() and 0xFF
            isLast = (b0 and 0x80) != 0
            val blockType = b0 and 0x7F
            val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            if (blockType == 127 || pos + blockLen > fileLen) break
            if (blockType == 4 && blockLen in 1..(MAX_LYRIC_FRAME_BYTES * 2)) {
                val data = readAt(handle, pos, blockLen) ?: break
                parseVorbisCommentLyrics(data)?.let { return it }
            }
            pos += blockLen
        }
        return null
    }

    private fun parseVorbisCommentLyrics(data: ByteArray): String? {
        if (data.size < 8) return null
        val vendorLen = readU32LE(data, 0)
        var ptr = 4 + vendorLen
        if (vendorLen < 0 || ptr + 4 > data.size) return null
        val count = readU32LE(data, ptr)
        ptr += 4
        if (count <= 0 || count > 4096) return null
        for (i in 0 until count) {
            if (ptr + 4 > data.size) break
            val entryLen = readU32LE(data, ptr)
            ptr += 4
            if (entryLen < 0 || ptr + entryLen > data.size) break
            val entry = data.decodeToString(ptr, ptr + entryLen)
            ptr += entryLen
            val eqIdx = entry.indexOf('=')
            if (eqIdx > 0) {
                val key = entry.substring(0, eqIdx).trim().uppercase()
                if (key in setOf("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS", "LYRIC")) {
                    val value = entry.substring(eqIdx + 1).trim()
                    if (value.isNotEmpty()) return value
                }
            }
        }
        return null
    }

    private fun readM4aLyrics(handle: FileHandle, fileLen: Long): String? {
        var ptr = 0L
        while (ptr + 8L <= fileLen) {
            val hdr = readAt(handle, ptr, 8) ?: break
            var sz = readU32BE(hdr, 0)
            val type = ByteEncoding.decodeIso88591(hdr, 4, 4)
            var hdrSize = 8
            if (sz == 1L && ptr + 16L <= fileLen) {
                val extSz = readAt(handle, ptr + 8L, 8) ?: break
                sz = readI64BE(extSz, 0)
                hdrSize = 16
            } else if (sz == 0L) {
                sz = fileLen - ptr
            }
            if (sz < hdrSize || ptr + sz > fileLen) break
            if (type == "moov" && sz <= MAX_MOOV_SIZE) {
                val moov = readAt(handle, ptr, sz.toInt()) ?: return null
                return extractLyricsFromMp4Container(moov, hdrSize, moov.size)
            }
            ptr += sz
        }
        return null
    }

    private fun extractLyricsFromMp4Container(buf: ByteArray, start: Int, end: Int): String? {
        var ptr = start
        while (ptr + 8 <= end) {
            var sz = readU32BE(buf, ptr)
            val typeBytes0 = buf[ptr + 4]
            val type = ByteEncoding.decodeIso88591(buf, ptr + 4, 4)
            var hdr = 8
            if (sz == 1L && ptr + 16 <= end) {
                sz = readI64BE(buf, ptr + 8)
                hdr = 16
            } else if (sz == 0L) {
                sz = (end - ptr).toLong()
            }
            if (sz < hdr || ptr + sz > end) break
            val childStart = ptr + hdr
            val childEnd = ptr + sz.toInt()
            when {
                type == "udta" || type == "ilst" -> {
                    extractLyricsFromMp4Container(buf, childStart, childEnd)?.let { return it }
                }
                type == "meta" -> {
                    val metaChildrenStart = if (childStart + 4 <= childEnd) childStart + 4 else childStart
                    extractLyricsFromMp4Container(buf, metaChildrenStart, childEnd)?.let { return it }
                }
                typeBytes0 == 0xA9.toByte() &&
                    buf[ptr + 5] == 'l'.code.toByte() &&
                    buf[ptr + 6] == 'y'.code.toByte() &&
                    buf[ptr + 7] == 'r'.code.toByte() -> {
                    extractMp4DataText(buf, childStart, childEnd)?.let { return it }
                }
            }
            ptr = childEnd
        }
        return null
    }

    private fun extractMp4DataText(buf: ByteArray, start: Int, end: Int): String? {
        var ptr = start
        while (ptr + 8 <= end) {
            val sz = readU32BE(buf, ptr).toInt()
            val type = ByteEncoding.decodeIso88591(buf, ptr + 4, 4)
            if (sz < 8 || ptr + sz > end) break
            if (type == "data" && sz > 16) {
                return buf.decodeToString(ptr + 16, ptr + sz).trim().takeIf { it.isNotEmpty() }
            }
            ptr += sz
        }
        return null
    }

    private fun readU32LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
}
