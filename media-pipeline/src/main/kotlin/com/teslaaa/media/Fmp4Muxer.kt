package com.teslaaa.media

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Lightweight zero-transcoding ISO BMFF / fMP4 live muxer producing:
 *  - Init segment (`ftyp` + `moov` with `avcC` and `mvex/trex`)
 *  - One media segment per access unit (`moof` + `mdat` with 4-byte BE AVCC lengths)
 */
class Fmp4Muxer(
    val timescale: Int = TIMESCALE,
    val defaultFrameDurationTicks: Int = DEFAULT_FRAME_DURATION,
) {
    private var sequenceNumber: Int = 1
    private var baseMediaDecodeTime: Long = 0L

    @Synchronized
    fun reset() {
        sequenceNumber = 1
        baseMediaDecodeTime = 0L
    }

    fun buildInitSegment(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo? = runCatching { SpsParser.parse(sps) }.getOrNull(),
    ): ByteArray {
        val ftyp = box("ftyp") {
            writeFourCc("isom")
            writeUInt32(512)
            writeFourCc("isom")
            writeFourCc("iso5")
            writeFourCc("avc1")
            writeFourCc("mp41")
        }

        val moov = box("moov") {
            write(buildMvhd())
            write(buildTrak(sps, pps, width, height, spsInfo))
            write(buildMvex())
        }

        return concat(ftyp, moov)
    }

    @Synchronized
    fun buildMediaSegment(
        vclNals: List<ByteArray>,
        isKeyFrame: Boolean,
        frameDurationTicks: Int = defaultFrameDurationTicks,
    ): ByteArray {
        require(vclNals.isNotEmpty()) { "vclNals must not be empty" }

        val mdatPayload = ByteArrayOutputStream()
        for (nal in vclNals) {
            mdatPayload.writeUInt32(nal.size)
            mdatPayload.write(nal)
        }
        val avccBytes = mdatPayload.toByteArray()
        val mdatSize = 8 + avccBytes.size

        val seq = sequenceNumber++
        val decodeTime = baseMediaDecodeTime
        baseMediaDecodeTime += frameDurationTicks.toLong()

        // Placeholder pass computes exact moof size so trun.data_offset points right to mdat payload.
        val sampleFlags = if (isKeyFrame) SAMPLE_FLAGS_IDR else SAMPLE_FLAGS_NON_IDR
        val dummyMoof = buildMoof(
            seq = seq,
            decodeTime = decodeTime,
            sampleDuration = frameDurationTicks,
            sampleSize = avccBytes.size,
            sampleFlags = sampleFlags,
            dataOffset = 0,
        )
        val dataOffset = dummyMoof.size + 8
        val moof = buildMoof(
            seq = seq,
            decodeTime = decodeTime,
            sampleDuration = frameDurationTicks,
            sampleSize = avccBytes.size,
            sampleFlags = sampleFlags,
            dataOffset = dataOffset,
        )
        check(moof.size == dummyMoof.size) { "moof size mismatch" }

        val mdat = ByteArrayOutputStream(mdatSize)
        mdat.writeUInt32(mdatSize)
        mdat.writeFourCc("mdat")
        mdat.write(avccBytes)

        return concat(moof, mdat.toByteArray())
    }

    private fun buildMvhd(): ByteArray = fullBox("mvhd", version = 0, flags = 0) {
        writeUInt32(0) // creation_time
        writeUInt32(0) // modification_time
        writeUInt32(timescale)
        writeUInt32(0) // duration (live)
        writeUInt32(0x00010000) // rate = 1.0
        writeUInt16(0x0100) // volume = 1.0
        writeZeros(10) // reserved
        writeIdentityMatrix()
        writeZeros(24) // pre_defined
        writeUInt32(2) // next_track_ID
    }

    private fun buildTrak(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("trak") {
        write(buildTkhd(width, height))
        write(buildMdia(sps, pps, width, height, spsInfo))
    }

    private fun buildTkhd(width: Int, height: Int): ByteArray = fullBox("tkhd", version = 0, flags = 0x000003) {
        writeUInt32(0) // creation_time
        writeUInt32(0) // modification_time
        writeUInt32(TRACK_ID)
        writeUInt32(0) // reserved
        writeUInt32(0) // duration
        writeZeros(8) // reserved
        writeUInt16(0) // layer
        writeUInt16(0) // alternate_group
        writeUInt16(0) // volume
        writeUInt16(0) // reserved
        writeIdentityMatrix()
        writeUInt32(width shl 16) // 16.16 fixed-point width
        writeUInt32(height shl 16) // 16.16 fixed-point height
    }

    private fun buildMdia(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("mdia") {
        write(
            fullBox("mdhd", version = 0, flags = 0) {
                writeUInt32(0) // creation_time
                writeUInt32(0) // modification_time
                writeUInt32(timescale)
                writeUInt32(0) // duration
                writeUInt16(0x55C4) // ISO-639-2 "und"
                writeUInt16(0) // pre_defined
            },
        )
        write(
            fullBox("hdlr", version = 0, flags = 0) {
                writeUInt32(0) // pre_defined
                writeFourCc("vide")
                writeZeros(12) // reserved
                write("VideoHandler\u0000".toByteArray(StandardCharsets.US_ASCII))
            },
        )
        write(buildMinf(sps, pps, width, height, spsInfo))
    }

    private fun buildMinf(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("minf") {
        write(
            fullBox("vmhd", version = 0, flags = 0x000001) {
                writeUInt16(0) // graphicsmode
                writeZeros(6) // opcolor
            },
        )
        write(
            box("dinf") {
                write(
                    fullBox("dref", version = 0, flags = 0) {
                        writeUInt32(1) // entry_count
                        write(fullBox("url ", version = 0, flags = 0x000001) {})
                    },
                )
            },
        )
        write(buildStbl(sps, pps, width, height, spsInfo))
    }

    private fun buildStbl(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("stbl") {
        write(
            fullBox("stsd", version = 0, flags = 0) {
                writeUInt32(1) // entry_count
                write(buildAvc1(sps, pps, width, height, spsInfo))
            },
        )
        write(fullBox("stts", version = 0, flags = 0) { writeUInt32(0) })
        write(fullBox("stsc", version = 0, flags = 0) { writeUInt32(0) })
        write(
            fullBox("stsz", version = 0, flags = 0) {
                writeUInt32(0) // sample_size
                writeUInt32(0) // sample_count
            },
        )
        write(fullBox("stco", version = 0, flags = 0) { writeUInt32(0) })
    }

    private fun buildAvc1(
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("avc1") {
        writeZeros(6) // reserved
        writeUInt16(1) // data_reference_index
        writeZeros(16) // pre_defined + reserved
        writeUInt16(width)
        writeUInt16(height)
        writeUInt32(0x00480000) // horizresolution = 72 dpi
        writeUInt32(0x00480000) // vertresolution = 72 dpi
        writeUInt32(0) // reserved
        writeUInt16(1) // frame_count
        writeZeros(32) // compressorname
        writeUInt16(0x0018) // depth = 24
        writeUInt16(0xFFFF) // pre_defined = -1
        write(buildAvcC(sps, pps, spsInfo))
    }

    private fun buildAvcC(
        sps: ByteArray,
        pps: ByteArray,
        spsInfo: SpsParser.SpsInfo?,
    ): ByteArray = box("avcC") {
        require(sps.size >= 4) { "SPS must be at least 4 bytes" }
        val profileIdc = sps[1].toInt() and 0xFF
        write(1) // configurationVersion
        write(profileIdc)
        write(sps[2].toInt() and 0xFF) // profile_compatibility
        write(sps[3].toInt() and 0xFF) // AVCLevelIndication
        write(0xFF) // 6 bits reserved (111111) + lengthSizeMinusOne (3 => 4-byte lengths)
        write(0xE1) // 3 bits reserved (111) + numOfSequenceParameterSets (1)
        writeUInt16(sps.size)
        write(sps)
        write(1) // numOfPictureParameterSets
        writeUInt16(pps.size)
        write(pps)

        // ISO/IEC 14496-15 extension required by strict decoders for High profiles.
        if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 144) {
            val chroma = (spsInfo?.chromaFormatIdc ?: 1) and 0x03
            val bitDepthLuma = (spsInfo?.bitDepthLumaMinus8 ?: 0) and 0x07
            val bitDepthChroma = (spsInfo?.bitDepthChromaMinus8 ?: 0) and 0x07
            write(0xFC or chroma)
            write(0xF8 or bitDepthLuma)
            write(0xF8 or bitDepthChroma)
            write(0) // numOfSequenceParameterSetExt
        }
    }

    private fun buildMvex(): ByteArray = box("mvex") {
        write(
            fullBox("trex", version = 0, flags = 0) {
                writeUInt32(TRACK_ID)
                writeUInt32(1) // default_sample_description_index
                writeUInt32(defaultFrameDurationTicks)
                writeUInt32(0) // default_sample_size
                writeUInt32(0) // default_sample_flags
            },
        )
    }

    private fun buildMoof(
        seq: Int,
        decodeTime: Long,
        sampleDuration: Int,
        sampleSize: Int,
        sampleFlags: Int,
        dataOffset: Int,
    ): ByteArray = box("moof") {
        write(
            fullBox("mfhd", version = 0, flags = 0) {
                writeUInt32(seq)
            },
        )
        write(
            box("traf") {
                write(
                    fullBox("tfhd", version = 0, flags = TFHD_DEFAULT_BASE_IS_MOOF) {
                        writeUInt32(TRACK_ID)
                    },
                )
                write(
                    fullBox("tfdt", version = 1, flags = 0) {
                        writeUInt64(decodeTime)
                    },
                )
                write(
                    fullBox("trun", version = 0, flags = TRUN_FLAGS) {
                        writeUInt32(1) // sample_count
                        writeUInt32(dataOffset) // data_offset relative to moof start
                        writeUInt32(sampleDuration)
                        writeUInt32(sampleSize)
                        writeUInt32(sampleFlags)
                    },
                )
            },
        )
    }

    private inline fun box(type: String, body: ByteArrayOutputStream.() -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().apply(body).toByteArray()
        val out = ByteArrayOutputStream(8 + payload.size)
        out.writeUInt32(8 + payload.size)
        out.writeFourCc(type)
        out.write(payload)
        return out.toByteArray()
    }

    private inline fun fullBox(
        type: String,
        version: Int,
        flags: Int,
        body: ByteArrayOutputStream.() -> Unit,
    ): ByteArray = box(type) {
        write(version and 0xFF)
        write((flags ushr 16) and 0xFF)
        write((flags ushr 8) and 0xFF)
        write(flags and 0xFF)
        body()
    }

    private fun ByteArrayOutputStream.writeFourCc(cc: String) {
        require(cc.length == 4) { "Box type must be 4 ASCII chars: '$cc'" }
        write(cc.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun ByteArrayOutputStream.writeUInt16(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUInt32(value: Int) {
        write((value ushr 24) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUInt64(value: Long) {
        val buf = ByteBuffer.allocate(8).putLong(value).array()
        write(buf)
    }

    private fun ByteArrayOutputStream.writeZeros(count: Int) {
        repeat(count) { write(0) }
    }

    private fun ByteArrayOutputStream.writeIdentityMatrix() {
        writeUInt32(0x00010000); writeUInt32(0); writeUInt32(0)
        writeUInt32(0); writeUInt32(0x00010000); writeUInt32(0)
        writeUInt32(0); writeUInt32(0); writeUInt32(0x40000000)
    }

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val result = ByteArray(total)
        var offset = 0
        for (arr in arrays) {
            System.arraycopy(arr, 0, result, offset, arr.size)
            offset += arr.size
        }
        return result
    }

    companion object {
        const val TIMESCALE = 90_000
        const val DEFAULT_FRAME_DURATION = 3_000 // 30 fps at 90 kHz
        private const val TRACK_ID = 1
        private const val TFHD_DEFAULT_BASE_IS_MOOF = 0x020000
        // data-offset-present (0x1) | sample-duration (0x100) | sample-size (0x200) | sample-flags (0x400)
        private const val TRUN_FLAGS = 0x000701
        const val SAMPLE_FLAGS_IDR = 0x02000000
        const val SAMPLE_FLAGS_NON_IDR = 0x01010000
    }
}
