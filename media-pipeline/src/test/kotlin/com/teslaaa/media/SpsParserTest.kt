package com.teslaaa.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpsParserTest {
    @Test
    fun `parses real ffmpeg 720p Baseline SPS`() {
        val raw = javaClass.getResourceAsStream("/sample_720p_baseline.h264")!!.use { it.readBytes() }
        val sps = AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_SPS }.data

        val info = SpsParser.parse(sps)
        assertTrue(info.codecString.startsWith("avc1.42"), "Expected Baseline profile codec string, got ${info.codecString}")
        assertEquals(1280, info.width)
        assertEquals(720, info.height)
    }

    @Test
    fun `parses real ffmpeg 480p High profile SPS`() {
        val raw = javaClass.getResourceAsStream("/sample_480p_high.h264")!!.use { it.readBytes() }
        val sps = AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_SPS }.data

        val info = SpsParser.parse(sps)
        assertTrue(info.codecString.startsWith("avc1.64"), "Expected High profile codec string, got ${info.codecString}")
        assertEquals(800, info.width)
        assertEquals(480, info.height)
        assertEquals(1, info.chromaFormatIdc)
    }
}
