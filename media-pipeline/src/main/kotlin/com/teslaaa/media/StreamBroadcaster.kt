package com.teslaaa.media

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.slf4j.LoggerFactory
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class StreamConfig(
    val codec: String,
    val width: Int,
    val height: Int,
)

data class StreamStats(
    val fps: Double = 0.0,
    val clients: Int = 0,
    val droppedFrames: Long = 0L,
    val codec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
)

sealed interface StreamMessage {
    data class Config(val config: StreamConfig) : StreamMessage
    data class InitSegment(val bytes: ByteArray) : StreamMessage
    data class MediaFragment(val bytes: ByteArray, val isKeyFrame: Boolean) : StreamMessage
}

/**
 * Coordinates SPS/PPS init segment caching, dynamic config updates, keyframe-aligned
 * client onboarding, and bounded-queue backpressure dropping for MCU2 stability.
 */
class StreamBroadcaster(
    private val muxer: Fmp4Muxer = Fmp4Muxer(),
    private val mediaQueueCapacity: Int = 4,
    private val onKeyframeRequested: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = LoggerFactory.getLogger(StreamBroadcaster::class.java)

    class ClientSubscription internal constructor(
        val id: String,
        val controlChannel: Channel<StreamMessage>,
        val mediaChannel: Channel<StreamMessage.MediaFragment>,
        internal val awaitingKeyframe: AtomicBoolean,
        private val onClose: () -> Unit,
    ) : AutoCloseable {
        val isAwaitingKeyframe: Boolean
            get() = awaitingKeyframe.get()

        override fun close() {
            onClose()
        }
    }

    private val clients = ConcurrentHashMap<String, ClientSubscription>()
    private val droppedFrames = AtomicLong(0L)
    private val frameTimestampsMs = ArrayDeque<Long>()

    private val stateLock = Any()
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var cachedSpsInfo: SpsParser.SpsInfo? = null
    private var cachedInitSegment: ByteArray? = null
    private var cachedConfig: StreamConfig? = null
    private var lastTimestampUs: Long? = null

    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()

    val currentConfig: StreamConfig?
        get() = synchronized(stateLock) { cachedConfig }

    val currentInitSegment: ByteArray?
        get() = synchronized(stateLock) { cachedInitSegment }

    fun subscribe(): ClientSubscription {
        val id = UUID.randomUUID().toString()
        val control = Channel<StreamMessage>(capacity = 16)
        val media = Channel<StreamMessage.MediaFragment>(capacity = mediaQueueCapacity)
        val awaiting = AtomicBoolean(true)

        val subscription = ClientSubscription(
            id = id,
            controlChannel = control,
            mediaChannel = media,
            awaitingKeyframe = awaiting,
            onClose = { unsubscribe(id) },
        )

        val initSnapshot: Pair<StreamConfig?, ByteArray?>
        synchronized(stateLock) {
            clients[id] = subscription
            initSnapshot = cachedConfig to cachedInitSegment
        }

        val (config, init) = initSnapshot
        if (config != null) {
            control.trySend(StreamMessage.Config(config))
        }
        if (init != null) {
            control.trySend(StreamMessage.InitSegment(init))
        }

        publishStats()
        onKeyframeRequested()
        return subscription
    }

    fun unsubscribe(clientId: String) {
        val removed = clients.remove(clientId)
        if (removed != null) {
            removed.controlChannel.close()
            removed.mediaChannel.close()
            publishStats()
        }
    }

    fun requestKeyframe() {
        onKeyframeRequested()
    }

    fun reset() {
        synchronized(stateLock) {
            muxer.reset()
            lastTimestampUs = null
            frameTimestampsMs.clear()
        }
        publishStats()
    }

    fun onAnnexBData(annexB: ByteArray, timestampUs: Long = 0L) {
        val au = AnnexBParser.parseAccessUnit(annexB)
        var newConfig: StreamConfig? = null
        var newInit: ByteArray? = null
        var fragment: StreamMessage.MediaFragment? = null

        synchronized(stateLock) {
            var spsOrPpsChanged = false
            if (au.sps != null && (cachedSps == null || !au.sps.contentEquals(cachedSps))) {
                cachedSps = au.sps
                cachedSpsInfo = runCatching { SpsParser.parse(au.sps) }
                    .onFailure { logger.warn("Failed to parse SPS: {}", it.message) }
                    .getOrNull()
                spsOrPpsChanged = true
            }
            if (au.pps != null && (cachedPps == null || !au.pps.contentEquals(cachedPps))) {
                cachedPps = au.pps
                spsOrPpsChanged = true
            }

            val sps = cachedSps
            val pps = cachedPps
            if (spsOrPpsChanged && sps != null && pps != null) {
                val info = cachedSpsInfo
                val width = info?.width ?: 1280
                val height = info?.height ?: 720
                val codec = info?.codecString ?: "avc1.42E01E"
                val init = muxer.buildInitSegment(sps, pps, width, height, info)
                val cfg = StreamConfig(codec = codec, width = width, height = height)
                cachedInitSegment = init
                cachedConfig = cfg
                newConfig = cfg
                newInit = init
            }

            if (au.vclNals.isNotEmpty() && cachedInitSegment != null) {
                val durationTicks = computeDurationTicks(timestampUs)
                val bytes = muxer.buildMediaSegment(
                    vclNals = au.vclNals,
                    isKeyFrame = au.isKeyFrame,
                    frameDurationTicks = durationTicks,
                )
                fragment = StreamMessage.MediaFragment(bytes = bytes, isKeyFrame = au.isKeyFrame)
                recordFrameTimestamp(clockMs())
            }
        }

        if (newConfig != null && newInit != null) {
            for (client in clients.values) {
                enqueueControl(client, StreamMessage.Config(newConfig))
                enqueueControl(client, StreamMessage.InitSegment(newInit))
                // After codec/SPS changes, align client cleanly on an IDR frame.
                client.awaitingKeyframe.set(true)
            }
        }

        if (fragment != null) {
            fanOutMedia(fragment)
        }

        publishStats()
    }

    private fun computeDurationTicks(timestampUs: Long): Int {
        val prev = lastTimestampUs
        if (timestampUs > 0L) {
            lastTimestampUs = timestampUs
        }
        if (prev == null || timestampUs <= prev) {
            return muxer.defaultFrameDurationTicks
        }
        val deltaUs = timestampUs - prev
        // Clamp wild timestamp gaps so MSE timeline remains smooth.
        return if (deltaUs in 5_000L..250_000L) {
            ((deltaUs * muxer.timescale) / 1_000_000L).toInt().coerceAtLeast(1)
        } else {
            muxer.defaultFrameDurationTicks
        }
    }

    private fun enqueueControl(client: ClientSubscription, msg: StreamMessage) {
        if (!client.controlChannel.trySend(msg).isSuccess) {
            // Drain oldest control entry so latest config/init always wins.
            client.controlChannel.tryReceive()
            client.controlChannel.trySend(msg)
        }
    }

    private fun fanOutMedia(fragment: StreamMessage.MediaFragment) {
        for (client in clients.values) {
            if (client.awaitingKeyframe.get()) {
                if (!fragment.isKeyFrame) {
                    continue
                }
                client.awaitingKeyframe.set(false)
            }

            if (client.mediaChannel.trySend(fragment).isSuccess) {
                continue
            }

            if (fragment.isKeyFrame) {
                // Evict stale queued frames so the fresh IDR is delivered immediately.
                while (client.mediaChannel.tryReceive().isSuccess) {
                    droppedFrames.incrementAndGet()
                }
                if (!client.mediaChannel.trySend(fragment).isSuccess) {
                    droppedFrames.incrementAndGet()
                    client.awaitingKeyframe.set(true)
                }
            } else {
                droppedFrames.incrementAndGet()
                client.awaitingKeyframe.set(true)
            }
        }
    }

    private fun recordFrameTimestamp(nowMs: Long) {
        frameTimestampsMs.addLast(nowMs)
        val cutoff = nowMs - 2_000L
        while (frameTimestampsMs.isNotEmpty() && frameTimestampsMs.first() < cutoff) {
            frameTimestampsMs.removeFirst()
        }
    }

    private fun publishStats() {
        val (fps, cfg) = synchronized(stateLock) {
            val nowMs = clockMs()
            val cutoff = nowMs - 2_000L
            while (frameTimestampsMs.isNotEmpty() && frameTimestampsMs.first() < cutoff) {
                frameTimestampsMs.removeFirst()
            }
            val computedFps = if (frameTimestampsMs.size >= 2) {
                val spanMs = (frameTimestampsMs.last() - frameTimestampsMs.first()).coerceAtLeast(1L)
                ((frameTimestampsMs.size - 1) * 1000.0) / spanMs
            } else {
                0.0
            }
            computedFps to cachedConfig
        }
        _stats.value = StreamStats(
            fps = fps,
            clients = clients.size,
            droppedFrames = droppedFrames.get(),
            codec = cfg?.codec,
            width = cfg?.width ?: 0,
            height = cfg?.height ?: 0,
        )
    }
}
