package io.github.thatsfguy.meshcore.engine

import io.github.thatsfguy.meshcore.protocol.DeviceEvent
import io.github.thatsfguy.meshcore.protocol.RadioNotificationSettings
import io.github.thatsfguy.meshcore.transport.Transport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A settings handle for one connection to one companion radio. */
class RadioNotificationSession internal constructor(internal val transport: Transport) {
    internal val replies = MutableSharedFlow<DeviceEvent>(extraBufferCapacity = 64)
    internal val messagesWaiting = Channel<Unit>(Channel.CONFLATED)

    internal val reportedSettings = MutableStateFlow(RadioNotificationSettings())
    val settings = reportedSettings.asStateFlow()

    internal val saving = MutableStateFlow(false)
    val isSaving = saving.asStateFlow()
}
