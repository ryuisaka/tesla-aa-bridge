package com.teslaaa.media

/**
 * Parses H.264 Annex-B byte streams (0x000001 and 0x00000001 start codes)
 * into individual NAL units and grouped Access Units.
 */
object AnnexBParser {
    const val NAL_NON_IDR = 1
    const val NAL_IDR = 5
    const val NAL_SEI = 6
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    const val NAL_AUD = 9

    data class NalUnit(
        val type: Int,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NalUnit) return false
            return type == other.type && data.contentEquals(other.data)
        }

        override fun hashCode(): Int = 31 * type + data.contentHashCode()
    }

    data class ParsedAccessUnit(
        val sps: ByteArray?,
        val pps: ByteArray?,
        val vclNals: List<ByteArray>,
        val isKeyFrame: Boolean,
    )

    fun extractNalUnits(data: ByteArray): List<NalUnit> {
        val starts = findStartCodes(data)
        if (starts.isEmpty()) return emptyList()

        val result = ArrayList<NalUnit>(starts.size)
        for (i in starts.indices) {
            val payloadStart = starts[i].second
            var payloadEnd = if (i + 1 < starts.size) starts[i + 1].first else data.size
            // Trim trailing zero padding bytes that may sit before the next start code or EOF.
            while (payloadEnd > payloadStart && data[payloadEnd - 1].toInt() == 0) {
                payloadEnd--
            }
            if (payloadEnd <= payloadStart) continue
            val nalBytes = data.copyOfRange(payloadStart, payloadEnd)
            val nalType = nalBytes[0].toInt() and 0x1F
            result.add(NalUnit(nalType, nalBytes))
        }
        return result
    }

    fun parseAccessUnit(data: ByteArray): ParsedAccessUnit {
        val nals = extractNalUnits(data)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val vclNals = ArrayList<ByteArray>()
        var isKeyFrame = false

        for (nal in nals) {
            when (nal.type) {
                NAL_SPS -> sps = nal.data
                NAL_PPS -> pps = nal.data
                NAL_IDR -> {
                    vclNals.add(nal.data)
                    isKeyFrame = true
                }
                NAL_NON_IDR -> vclNals.add(nal.data)
                // Omit SEI / AUD from mdat to keep fragments lean for MCU2 MSE decoding.
                NAL_SEI, NAL_AUD -> Unit
                else -> Unit
            }
        }
        return ParsedAccessUnit(
            sps = sps,
            pps = pps,
            vclNals = vclNals,
            isKeyFrame = isKeyFrame,
        )
    }

    /**
     * Returns pairs of (startCodeOffset, nalPayloadStartOffset).
     */
    private fun findStartCodes(data: ByteArray): List<Pair<Int, Int>> {
        val positions = ArrayList<Pair<Int, Int>>()
        var i = 0
        val limit = data.size - 3
        while (i <= limit) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    positions.add(i to (i + 3))
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    positions.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        return positions
    }
}
