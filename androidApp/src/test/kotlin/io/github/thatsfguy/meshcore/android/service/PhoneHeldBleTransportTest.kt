package io.github.thatsfguy.meshcore.android.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.thatsfguy.meshcore.android.StorageSession
import io.github.thatsfguy.meshcore.platform.BleTransport
import io.github.thatsfguy.meshcore.platform.PassiveBleConnection
import io.github.thatsfguy.meshcore.transport.TransportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneHeldBleTransportTest {
    private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun Any.setField(name: String, value: Any?) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    @Test fun mtuCallbacksExposeOnlyMeasuredCapacityAndRevokeOldSnapshots() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val transport = BleTransport(context, device, backgroundScope)
        assertNull(transport.passiveBleConnection)
        val initial = PassiveBleConnection(23)
        transport.setField("connectionLease", initial)
        @Suppress("UNCHECKED_CAST")
        (transport.field("_state") as MutableStateFlow<TransportState>).value = TransportState.Connected
        assertEquals(20, transport.passiveBleConnection?.maxWriteBytes)
        val callback = transport.field("callback") as BluetoothGattCallback
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        transport.setField("gatt", gatt)
        transport.setField("connectionAttempt", Any())
        var revoked = 0
        initial.onEnd { revoked++ }
        callback.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
        assertFalse(initial.active)
        assertEquals(1, revoked)
        val measured = assertNotNull(transport.passiveBleConnection)
        assertEquals(244, measured.maxWriteBytes)
        val staleGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        callback.onMtuChanged(staleGatt, 517, BluetoothGatt.GATT_SUCCESS)
        assertSame(measured, transport.passiveBleConnection)
        assertEquals(247, transport.field("negotiatedMtu"))
        callback.onMtuChanged(gatt, 517, BluetoothGatt.GATT_FAILURE)
        assertSame(measured, transport.passiveBleConnection)
        callback.onMtuChanged(gatt, 22, BluetoothGatt.GATT_SUCCESS)
        assertSame(measured, transport.passiveBleConnection)
        measured.onEnd { revoked++ }
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertFalse(measured.active)
        assertEquals(2, revoked)
        assertNull(transport.passiveBleConnection)
    }

    @Test fun mtuCallbackDuringTeardownCannotRepublishALeaseOrEnableResearch() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val transport = BleTransport(context, device, backgroundScope)
        val lease = PassiveBleConnection(247)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        transport.setField("gatt", gatt)
        transport.setField("connectionAttempt", Any())
        transport.setField("connectionLease", lease)
        @Suppress("UNCHECKED_CAST")
        (transport.field("_state") as MutableStateFlow<TransportState>).value = TransportState.Connected
        val storage = StorageSession(1, Any())
        val controller = PhoneHeldResearchController({
            PhoneHeldResearchContext(storage, true, 1, transport, true)
        })
        assertEquals(PhoneHeldAvailability.ACTIVE, controller.enable().availability)
        val callback = transport.field("callback") as BluetoothGattCallback
        var observedLease: PassiveBleConnection? = lease
        var observedState: TransportState? = null
        var observedAvailability: PhoneHeldAvailability? = null
        var callbackCompleted = false
        lease.onEnd {
            callback.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
            observedLease = transport.passiveBleConnection
            observedState = transport.state.value
            observedAvailability = controller.enable().availability
            callbackCompleted = true
        }
        transport.javaClass.getDeclaredMethod("disconnectInternal").apply { isAccessible = true }.invoke(transport)
        // Assertions stay outside end listeners, whose exceptions are deliberately isolated.
        assertEquals(true, callbackCompleted)
        assertNull(observedLease)
        assertEquals(TransportState.Disconnected, observedState)
        assertEquals(PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED, observedAvailability)
        assertFalse(lease.active)
        assertNull(transport.passiveBleConnection)
        assertEquals(TransportState.Disconnected, transport.state.value)
        assertEquals(PhoneHeldAvailability.TRANSPORT_NOT_CONNECTED, controller.enable().availability)
        storage.revoke()
    }

    @Test fun teardownAndErrorEndLeasesSynchronously() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        for (edge in listOf("teardown", "error", "connecting")) {
            val transport = BleTransport(context, device, backgroundScope)
            val lease = PassiveBleConnection(247)
            transport.setField("connectionLease", lease)
            @Suppress("UNCHECKED_CAST")
            (transport.field("_state") as MutableStateFlow<TransportState>).value = TransportState.Connected
            var ended = false
            lease.onEnd { ended = true }
            if (edge == "teardown") {
                transport.javaClass.getDeclaredMethod("disconnectInternal").apply { isAccessible = true }.invoke(transport)
            } else {
                transport.javaClass.getDeclaredMethod("publishState", TransportState::class.java)
                    .apply { isAccessible = true }.invoke(transport,
                        if (edge == "error") TransportState.Error else TransportState.Connecting)
            }
            assertEquals(true, ended, edge)
            assertFalse(lease.active)
            assertNull(transport.passiveBleConnection)
        }
    }
}
