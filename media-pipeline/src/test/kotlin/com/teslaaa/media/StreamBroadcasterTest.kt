package com.teslaaa.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class StreamBroadcasterTest {
    private val sps720: ByteArray by lazy {
        val raw = javaClass.getResourceAsStream("/sample_720p_baseline.h264")!!.use { it.readBytes() }
        AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_SPS }.data
    }
    private val pps720: ByteArray by lazy {
        val raw = javaClass.getResourceAsStream("/sample_720p_baseline.h264")!!.use { it.readBytes() }
        AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_PPS }.data
    }
    private val sps480: ByteArray by lazy {
        val raw = javaClass.getResourceAsStream("/sample_480p_high.h264")!!.use { it.readBytes() }
        AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_SPS }.data
    }
    private val pps480: ByteArray by lazy {
        val raw = javaClass.getResourceAsStream("/sample_480p_high.h264")!!.use { it.readBytes() }
        AnnexBParser.extractNalUnits(raw).first { it.type == AnnexBParser.NAL_PPS }.data
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val sc = byteArrayOf(0, 0, 0, 1)
        return nals.fold(ByteArray(0)) { acc, nal -> acc + sc + nal }
    }

    @Test
    fun `late subscriber receives cached init and waits for IDR before media`() {
        val keyframeRequests = AtomicInteger(0)
        val broadcaster = StreamBroadcaster(
            mediaQueueCapacity = 4,
            onKeyframeRequested = { keyframeRequests.incrementAndGet() },
        )

        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x01, 0x02)
        val pFrame = byteArrayOf(0x41, 0x9A.toByte(), 0x03, 0x04)

        broadcaster.onAnnexBData(annexB(sps720, pps720, idr), 0L)

        val sub = broadcaster.subscribe()
        assertEquals(1, keyframeRequests.get())
        assertTrue(sub.isAwaitingKeyframe)

        val cfg = sub.controlChannel.tryReceive().getOrNull() as? StreamMessage.Config
        val init = sub.controlChannel.tryReceive().getOrNull() as? StreamMessage.InitSegment
        assertNotNull(cfg)
        assertEquals(1280, cfg!!.config.width)
        assertEquals(720, cfg.config.height)
        assertNotNull(init)

        // Non-IDR must be suppressed while waiting for keyframe.
        broadcaster.onAnnexBData(annexB(pFrame), 33_333L)
        assertNull(sub.mediaChannel.tryReceive().getOrNull())
        assertTrue(sub.isAwaitingKeyframe)

        // IDR clears awaitingKeyframe and delivers immediately.
        broadcaster.onAnnexBData(annexB(idr), 66_666L)
        assertFalse(sub.isAwaitingKeyframe)
        val frag1 = sub.mediaChannel.tryReceive().getOrNull()
        assertNotNull(frag1)
        assertTrue(frag1!!.isKeyFrame)

        // Subsequent P-frame now flows through.
        broadcaster.onAnnexBData(annexB(pFrame), 100_000L)
        val frag2 = sub.mediaChannel.tryReceive().getOrNull()
        assertNotNull(frag2)
        assertFalse(frag2!!.isKeyFrame)

        sub.close()
        assertEquals(0, broadcaster.stats.value.clients)
    }

    @Test
    fun `drops P-frames on full queue and recovers on next IDR`() {
        val broadcaster = StreamBroadcaster(mediaQueueCapacity = 2)
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x01)
        val pFrame = byteArrayOf(0x41, 0x9A.toByte(), 0x02)

        val sub = broadcaster.subscribe()
        broadcaster.onAnnexBData(annexB(sps720, pps720, idr), 0L)
        broadcaster.onAnnexBData(annexB(pFrame), 33_333L)
        // Queue capacity (2) is now full; next P-frame must be dropped and set awaitingKeyframe.
        broadcaster.onAnnexBData(annexB(pFrame), 66_666L)

        assertTrue(sub.isAwaitingKeyframe)
        assertEquals(1L, broadcaster.stats.value.droppedFrames)

        // Fresh IDR evicts stale frames and enqueues itself.
        broadcaster.onAnnexBData(annexB(idr), 100_000L)
        assertFalse(sub.isAwaitingKeyframe)
        val recovered = sub.mediaChannel.tryReceive().getOrNull()
        assertNotNull(recovered)
        assertTrue(recovered!!.isKeyFrame)
    }

    @Test
    fun `re-emits config and init segment when SPS changes`() {
        val broadcaster = StreamBroadcaster()
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x01)
        val sub = broadcaster.subscribe()

        broadcaster.onAnnexBData(annexB(sps720, pps720, idr), 0L)
        val cfg1 = sub.controlChannel.tryReceive().getOrNull() as StreamMessage.Config
        assertNotNull(sub.controlChannel.tryReceive().getOrNull() as? StreamMessage.InitSegment)
        assertEquals(1280, cfg1.config.width)

        broadcaster.onAnnexBData(annexB(sps480, pps480, idr), 33_333L)
        val cfg2 = sub.controlChannel.tryReceive().getOrNull() as StreamMessage.Config
        val init2 = sub.controlChannel.tryReceive().getOrNull() as? StreamMessage.InitSegment
        assertEquals(800, cfg2.config.width)
        assertEquals(480, cfg2.config.height)
        assertNotNull(init2)
    }
}
