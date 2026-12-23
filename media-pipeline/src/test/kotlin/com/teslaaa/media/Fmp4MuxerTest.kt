package com.teslaaa.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class Fmp4MuxerTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `builds valid ISO BMFF boxes and decodes cleanly with ffmpeg for Baseline 720p`() {
        verifyFixture("/sample_720p_baseline.h264", expectedWidth = 1280, expectedHeight = 720)
    }

    @Test
    fun `builds valid ISO BMFF boxes and decodes cleanly with ffmpeg for High 480p`() {
        verifyFixture("/sample_480p_high.h264", expectedWidth = 800, expectedHeight = 480)
    }

    private fun verifyFixture(resourcePath: String, expectedWidth: Int, expectedHeight: Int) {
        val raw = javaClass.getResourceAsStream(resourcePath)!!.use { it.readBytes() }
        val allNals = AnnexBParser.extractNalUnits(raw)
        val sps = allNals.first { it.type == AnnexBParser.NAL_SPS }.data
        val pps = allNals.first { it.type == AnnexBParser.NAL_PPS }.data
        val spsInfo = SpsParser.parse(sps)

        val muxer = Fmp4Muxer()
        val init = muxer.buildInitSegment(sps, pps, spsInfo.width, spsInfo.height, spsInfo)

        val initBoxes = parseTopLevelBoxes(init)
        assertEquals(listOf("ftyp", "moov"), initBoxes.map { it.type })
        assertTrue(findNestedBox(initBoxes[1].payload, "avcC") != null, "moov must contain avcC box")

        val vclNals = allNals.filter { it.type == AnnexBParser.NAL_IDR || it.type == AnnexBParser.NAL_NON_IDR }
        assertTrue(vclNals.size >= 4, "Fixture should contain multiple frames")

        val fullStream = ByteArrayOutputStream()
        fullStream.write(init)

        vclNals.forEachIndexed { idx, nal ->
            val isKeyFrame = (nal.type == AnnexBParser.NAL_IDR)
            val frag = muxer.buildMediaSegment(listOf(nal.data), isKeyFrame = isKeyFrame)
            val fragBoxes = parseTopLevelBoxes(frag)
            assertEquals(listOf("moof", "mdat"), fragBoxes.map { it.type })

            val moofSize = fragBoxes[0].totalSize
            val trun = findNestedBox(fragBoxes[0].payload, "trun")
            assertNotNull(trun, "moof must contain trun")
            val trunBuf = ByteBuffer.wrap(trun!!.payload)
            trunBuf.position(4) // skip version + flags
            val sampleCount = trunBuf.int
            val dataOffset = trunBuf.int
            val sampleDuration = trunBuf.int
            val sampleSize = trunBuf.int
            val sampleFlags = trunBuf.int

            assertEquals(1, sampleCount)
            assertEquals(moofSize + 8, dataOffset)
            assertEquals(Fmp4Muxer.DEFAULT_FRAME_DURATION, sampleDuration)
            assertEquals(4 + nal.data.size, sampleSize)
            assertEquals(
                if (isKeyFrame) Fmp4Muxer.SAMPLE_FLAGS_IDR else Fmp4Muxer.SAMPLE_FLAGS_NON_IDR,
                sampleFlags,
            )

            // Verify 4-byte BE AVCC length prefix inside mdat payload.
            val mdatPayload = fragBoxes[1].payload
            val avccLen = ByteBuffer.wrap(mdatPayload, 0, 4).int
            assertEquals(nal.data.size, avccLen)

            // Verify tfdt version 1 decode time increments monotonically.
            val tfdt = findNestedBox(fragBoxes[0].payload, "tfdt")!!
            val tfdtBuf = ByteBuffer.wrap(tfdt.payload)
            assertEquals(1, tfdtBuf.get().toInt()) // version 1
            tfdtBuf.position(4)
            assertEquals(idx.toLong() * Fmp4Muxer.DEFAULT_FRAME_DURATION, tfdtBuf.long)

            fullStream.write(frag)
        }

        val mp4Path = tempDir.resolve("output_${expectedWidth}x${expectedHeight}.mp4")
        mp4Path.toFile().writeBytes(fullStream.toByteArray())

        if (commandExists("ffprobe") && commandExists("ffmpeg")) {
            val probe = runCmd(
                "ffprobe", "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=codec_name,width,height,nb_read_frames",
                "-count_frames",
                "-of", "csv=p=0",
                mp4Path.toString(),
            )
            assertEquals(0, probe.exitCode, "ffprobe failed: ${probe.output}")
            val parts = probe.output.trim().split(",")
            assertEquals("h264", parts[0])
            assertEquals(expectedWidth.toString(), parts[1])
            assertEquals(expectedHeight.toString(), parts[2])
            assertEquals(vclNals.size.toString(), parts[3])

            val decode = runCmd("ffmpeg", "-v", "error", "-i", mp4Path.toString(), "-f", "null", "-")
            assertEquals(0, decode.exitCode, "ffmpeg decode failed: ${decode.output}")
            assertTrue(decode.output.isBlank(), "ffmpeg reported decode errors: ${decode.output}")
        }
    }

    private data class Box(val type: String, val totalSize: Int, val payload: ByteArray)

    private fun parseTopLevelBoxes(data: ByteArray): List<Box> {
        val boxes = ArrayList<Box>()
        var offset = 0
        while (offset + 8 <= data.size) {
            val size = ByteBuffer.wrap(data, offset, 4).int
            val type = String(data, offset + 4, 4, StandardCharsets.US_ASCII)
            require(size >= 8 && offset + size <= data.size) { "Invalid box $type size=$size at $offset" }
            boxes.add(Box(type, size, data.copyOfRange(offset + 8, offset + size)))
            offset += size
        }
        return boxes
    }

    private fun findNestedBox(containerPayload: ByteArray, targetType: String): Box? {
        val children = tryParseContainer(containerPayload)
        for (child in children) {
            if (child.type == targetType) return child
            val skip = when (child.type) {
                "stsd" -> 8 // version/flags + entry_count
                "avc1" -> 78 // VisualSampleEntry fixed fields
                else -> 0
            }
            if (child.payload.size > skip) {
                val found = findNestedBox(child.payload.copyOfRange(skip, child.payload.size), targetType)
                if (found != null) return found
            }
        }
        return null
    }

    private fun tryParseContainer(data: ByteArray): List<Box> {
        val boxes = ArrayList<Box>()
        var offset = 0
        while (offset + 8 <= data.size) {
            val size = ByteBuffer.wrap(data, offset, 4).int
            if (size < 8 || offset + size > data.size) return emptyList()
            val type = String(data, offset + 4, 4, StandardCharsets.US_ASCII)
            if (!type.all { it.code in 0x20..0x7E }) return emptyList()
            boxes.add(Box(type, size, data.copyOfRange(offset + 8, offset + size)))
            offset += size
        }
        return if (offset == data.size) boxes else emptyList()
    }

    private data class CmdResult(val exitCode: Int, val output: String)

    private fun commandExists(cmd: String): Boolean =
        runCatching { ProcessBuilder("which", cmd).start().waitFor() == 0 }.getOrDefault(false)

    private fun runCmd(vararg args: String): CmdResult {
        val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        return CmdResult(exitCode, output)
    }
}
