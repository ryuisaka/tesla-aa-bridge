package com.teslaaa.media

/**
 * Extracts MSE codec string (`avc1.PPCCLL`), frame dimensions, and High-profile
 * chroma/bit-depth metadata directly from an H.264 SPS NAL unit (without start code).
 */
object SpsParser {
    data class SpsInfo(
        val codecString: String,
        val width: Int,
        val height: Int,
        val profileIdc: Int,
        val constraintFlags: Int,
        val levelIdc: Int,
        val chromaFormatIdc: Int,
        val bitDepthLumaMinus8: Int,
        val bitDepthChromaMinus8: Int,
    )

    fun parse(spsNal: ByteArray): SpsInfo {
        require(spsNal.size >= 4) { "SPS NAL too short: ${spsNal.size} bytes" }
        val nalType = spsNal[0].toInt() and 0x1F
        require(nalType == AnnexBParser.NAL_SPS) { "Expected SPS NAL (7), got $nalType" }

        val rbsp = unescapeRbsp(spsNal, 1)
        val profileIdc = rbsp[0].toInt() and 0xFF
        val constraintFlags = rbsp[1].toInt() and 0xFF
        val levelIdc = rbsp[2].toInt() and 0xFF
        val codecString = "avc1.%02X%02X%02X".format(profileIdc, constraintFlags, levelIdc)

        val reader = BitReader(rbsp, startByte = 3)
        reader.readUe() // seq_parameter_set_id

        var chromaFormatIdc = 1
        var separateColourPlaneFlag = 0
        var bitDepthLumaMinus8 = 0
        var bitDepthChromaMinus8 = 0

        if (isHighProfile(profileIdc)) {
            chromaFormatIdc = reader.readUe()
            if (chromaFormatIdc == 3) {
                separateColourPlaneFlag = reader.readBits(1)
            }
            bitDepthLumaMinus8 = reader.readUe()
            bitDepthChromaMinus8 = reader.readUe()
            reader.readBits(1) // qpprime_y_zero_transform_bypass_flag
            val seqScalingMatrixPresentFlag = reader.readBits(1)
            if (seqScalingMatrixPresentFlag == 1) {
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    val scalingListPresent = reader.readBits(1)
                    if (scalingListPresent == 1) {
                        val sizeOfScalingList = if (i < 6) 16 else 64
                        skipScalingList(reader, sizeOfScalingList)
                    }
                }
            }
        }

        reader.readUe() // log2_max_frame_num_minus4
        val picOrderCntType = reader.readUe()
        when (picOrderCntType) {
            0 -> reader.readUe() // log2_max_pic_order_cnt_lsb_minus4
            1 -> {
                reader.readBits(1) // delta_pic_order_always_zero_flag
                reader.readSe() // offset_for_non_ref_pic
                reader.readSe() // offset_for_top_to_bottom_field
                val numRefFramesInPicOrderCntCycle = reader.readUe()
                repeat(numRefFramesInPicOrderCntCycle) {
                    reader.readSe()
                }
            }
        }

        reader.readUe() // max_num_ref_frames
        reader.readBits(1) // gaps_in_frame_num_value_allowed_flag
        val picWidthInMbsMinus1 = reader.readUe()
        val picHeightInMapUnitsMinus1 = reader.readUe()
        val frameMbsOnlyFlag = reader.readBits(1)
        if (frameMbsOnlyFlag == 0) {
            reader.readBits(1) // mb_adaptive_frame_field_flag
        }
        reader.readBits(1) // direct_8x8_inference_flag

        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        val frameCroppingFlag = reader.readBits(1)
        if (frameCroppingFlag == 1) {
            cropLeft = reader.readUe()
            cropRight = reader.readUe()
            cropTop = reader.readUe()
            cropBottom = reader.readUe()
        }

        val chromaArrayType = if (separateColourPlaneFlag == 0) chromaFormatIdc else 0
        val subWidthC = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
        val subHeightC = if (chromaArrayType == 1) 2 else 1
        val cropUnitX = if (chromaArrayType == 0) 1 else subWidthC
        val cropUnitY = (if (chromaArrayType == 0) 1 else subHeightC) * (2 - frameMbsOnlyFlag)

        val codedWidth = (picWidthInMbsMinus1 + 1) * 16
        val codedHeight = (picHeightInMapUnitsMinus1 + 1) * 16 * (2 - frameMbsOnlyFlag)
        val width = codedWidth - (cropLeft + cropRight) * cropUnitX
        val height = codedHeight - (cropTop + cropBottom) * cropUnitY

        return SpsInfo(
            codecString = codecString,
            width = width,
            height = height,
            profileIdc = profileIdc,
            constraintFlags = constraintFlags,
            levelIdc = levelIdc,
            chromaFormatIdc = chromaFormatIdc,
            bitDepthLumaMinus8 = bitDepthLumaMinus8,
            bitDepthChromaMinus8 = bitDepthChromaMinus8,
        )
    }

    internal fun isHighProfile(profileIdc: Int): Boolean =
        profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244 ||
            profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118 ||
            profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134 ||
            profileIdc == 135

    private fun skipScalingList(reader: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = reader.readSe()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private fun unescapeRbsp(data: ByteArray, offset: Int): ByteArray {
        val out = ArrayList<Byte>(data.size - offset)
        var i = offset
        var zeros = 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            if (zeros == 2 && b == 0x03) {
                zeros = 0
                i++
                continue
            }
            out.add(data[i])
            zeros = if (b == 0) zeros + 1 else 0
            i++
        }
        return ByteArray(out.size) { out[it] }
    }

    private class BitReader(
        private val bytes: ByteArray,
        startByte: Int,
    ) {
        private var bitPos = startByte * 8

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                val byteIndex = bitPos ushr 3
                val bitIndex = 7 - (bitPos and 7)
                if (byteIndex >= bytes.size) {
                    throw IllegalArgumentException("Unexpected end of SPS RBSP at bit $bitPos")
                }
                val bit = (bytes[byteIndex].toInt() ushr bitIndex) and 1
                value = (value shl 1) or bit
                bitPos++
            }
            return value
        }

        fun readUe(): Int {
            var leadingZeros = 0
            while (readBits(1) == 0) {
                leadingZeros++
                if (leadingZeros > 31) {
                    throw IllegalArgumentException("Invalid Exp-Golomb code in SPS")
                }
            }
            if (leadingZeros == 0) return 0
            val suffix = readBits(leadingZeros)
            return ((1 shl leadingZeros) - 1) + suffix
        }

        fun readSe(): Int {
            val codeNum = readUe()
            return if (codeNum and 1 == 1) (codeNum + 1) / 2 else -(codeNum / 2)
        }
    }
}
