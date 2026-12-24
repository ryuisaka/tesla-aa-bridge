package com.teslaaa.aap.channel

import com.teslaaa.aap.model.TouchAction
import com.teslaaa.aap.model.TouchInput
import com.teslaaa.aap.model.VirtualKey
import com.teslaaa.aap.transport.AapMessage
import oaa.proto.data.ButtonEventData.ButtonEvent
import oaa.proto.data.ButtonEventsData.ButtonEvents
import oaa.proto.data.TouchEventData.TouchEvent
import oaa.proto.data.TouchLocationData.TouchLocation
import oaa.proto.enums.StatusEnum.Status
import oaa.proto.enums.TouchActionEnum.TouchAction as ProtoTouchAction
import oaa.proto.ids.ControlMessageIdsEnum.ControlMessage
import oaa.proto.ids.InputChannelMessageIdsEnum.InputChannelMessage
import oaa.proto.messages.ChannelOpenResponseMessage.ChannelOpenResponse
import oaa.proto.messages.InputBindingRequestMessage.InputBindingRequest
import oaa.proto.messages.InputBindingResponseMessage.InputBindingResponse
import oaa.proto.messages.InputEventIndicationMessage.InputEventIndication
import java.util.LinkedHashMap

class InputSourceChannel(
    private val sender: MessageSender,
    private val timestampMicrosProvider: () -> Long = { System.nanoTime() / 1_000L },
) {
    private val activePointers = LinkedHashMap<Int, Pair<Int, Int>>()
    private val pointerLock = Any()

    suspend fun sendChannelOpenResponse(targetChannelId: Int = AapChannels.INPUT) {
        val resp = ChannelOpenResponse.newBuilder()
            .setStatus(Status.Enum.OK)
            .build()
        sender.send(
            AapMessage.of(
                channelId = targetChannelId,
                messageId = ControlMessage.Enum.CHANNEL_OPEN_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = true,
            ),
        )
    }

    suspend fun handleBindingRequest(body: ByteArray) {
        InputBindingRequest.newBuilder().mergeFrom(body).buildPartial()
        val resp = InputBindingResponse.newBuilder()
            .setStatus(Status.Enum.OK_VALUE)
            .build()
        sender.send(
            AapMessage.of(
                channelId = AapChannels.INPUT,
                messageId = InputChannelMessage.Enum.BINDING_RESPONSE_VALUE,
                body = resp.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun sendTouch(input: TouchInput) {
        val touchEvent = synchronized(pointerLock) {
            buildTouchEvent(input)
        } ?: return

        val indication = InputEventIndication.newBuilder()
            .setTimestamp(timestampMicrosProvider())
            .setTouchEvent(touchEvent)
            .build()

        sender.send(
            AapMessage.of(
                channelId = AapChannels.INPUT,
                messageId = InputChannelMessage.Enum.INPUT_EVENT_INDICATION_VALUE,
                body = indication.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    suspend fun sendVirtualKey(key: VirtualKey) {
        val down = buildButtonIndication(key.keycode, isPressed = true)
        sender.send(
            AapMessage.of(
                channelId = AapChannels.INPUT,
                messageId = InputChannelMessage.Enum.INPUT_EVENT_INDICATION_VALUE,
                body = down.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
        val up = buildButtonIndication(key.keycode, isPressed = false)
        sender.send(
            AapMessage.of(
                channelId = AapChannels.INPUT,
                messageId = InputChannelMessage.Enum.INPUT_EVENT_INDICATION_VALUE,
                body = up.toByteArray(),
                isEncrypted = true,
                isControl = false,
            ),
        )
    }

    fun clearPointers() {
        synchronized(pointerLock) {
            activePointers.clear()
        }
    }

    private fun buildTouchEvent(input: TouchInput): TouchEvent? {
        val action: ProtoTouchAction.Enum
        val actionIndex: Int
        val snapshot: List<Pair<Int, Pair<Int, Int>>>

        when (input.action) {
            TouchAction.DOWN -> {
                val existed = activePointers.containsKey(input.pointerId)
                activePointers[input.pointerId] = input.x to input.y
                snapshot = activePointers.entries.map { it.key to it.value }
                actionIndex = snapshot.indexOfFirst { it.first == input.pointerId }.coerceAtLeast(0)
                action = when {
                    existed -> ProtoTouchAction.Enum.DRAG
                    snapshot.size == 1 -> ProtoTouchAction.Enum.PRESS
                    else -> ProtoTouchAction.Enum.POINTER_DOWN
                }
            }

            TouchAction.MOVE -> {
                if (!activePointers.containsKey(input.pointerId)) {
                    activePointers[input.pointerId] = input.x to input.y
                } else {
                    activePointers[input.pointerId] = input.x to input.y
                }
                snapshot = activePointers.entries.map { it.key to it.value }
                actionIndex = snapshot.indexOfFirst { it.first == input.pointerId }.coerceAtLeast(0)
                action = ProtoTouchAction.Enum.DRAG
            }

            TouchAction.UP, TouchAction.CANCEL -> {
                if (!activePointers.containsKey(input.pointerId)) {
                    activePointers[input.pointerId] = input.x to input.y
                } else {
                    activePointers[input.pointerId] = input.x to input.y
                }
                snapshot = activePointers.entries.map { it.key to it.value }
                actionIndex = snapshot.indexOfFirst { it.first == input.pointerId }.coerceAtLeast(0)
                action = if (snapshot.size <= 1) {
                    ProtoTouchAction.Enum.RELEASE
                } else {
                    ProtoTouchAction.Enum.POINTER_UP
                }
                activePointers.remove(input.pointerId)
            }
        }

        val builder = TouchEvent.newBuilder()
            .setTouchAction(action)
            .setActionIndex(actionIndex)

        for ((pid, coords) in snapshot) {
            builder.addTouchLocation(
                TouchLocation.newBuilder()
                    .setX(coords.first.coerceAtLeast(0))
                    .setY(coords.second.coerceAtLeast(0))
                    .setPointerId(pid.coerceAtLeast(0))
                    .build(),
            )
        }
        return builder.build()
    }

    private fun buildButtonIndication(keycode: Int, isPressed: Boolean): InputEventIndication =
        InputEventIndication.newBuilder()
            .setTimestamp(timestampMicrosProvider())
            .setButtonEvent(
                ButtonEvents.newBuilder()
                    .addButtonEvents(
                        ButtonEvent.newBuilder()
                            .setKeycode(keycode)
                            .setIsPressed(isPressed)
                            .setMetaState(0)
                            .setLongPress(false)
                            .build(),
                    )
                    .build(),
            )
            .build()
}
