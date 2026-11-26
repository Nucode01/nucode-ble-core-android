package kr.co.nucode.ble.peripheral.internal

import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.internal.advertising.AdvertisingPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 기대값은 AOSP totalBytes 규칙과 요청서 §6 비콘 확인(Eddystone UID 는 31바이트에 딱 맞음)에서 끌어냈다. */
class AdvertisingPayloadTest {
    private fun short(value: Int) = BleUuid(UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", value)))
    private val custom = BleUuid(UUID.fromString("a7c31000-5c1e-4b6e-9f3a-1d2c3b4a5e60"))

    @Test
    fun `uuid length follows the Bluetooth base uuid`() {
        assertEquals(2, AdvertisingPayload.uuidBytes(short(0x180D)))
        assertEquals(4, AdvertisingPayload.uuidBytes(short(0x12345678)))
        assertEquals(16, AdvertisingPayload.uuidBytes(custom))
    }

    @Test
    fun `connectable advertisement counts flags and one field per uuid size`() {
        assertEquals(3, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest()))
        assertEquals(0, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(connectable = false)))
        assertEquals(3 + 18, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(serviceUuids = listOf(custom))))
        assertEquals(
            3 + (2 + 2 * 2) + 18,
            AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(serviceUuids = listOf(short(0x180D), short(0x180F), custom))),
        )
        assertEquals(3 + 3, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(includeTxPowerLevel = true)))
    }

    @Test
    fun `eddystone uid fits exactly and ibeacon fits only non connectable`() {
        val eddystone = AdvertiseRequest(
            serviceUuids = listOf(short(0xFEAA)),
            serviceData = mapOf(short(0xFEAA) to ByteArray(20)),
        )
        assertEquals(31, AdvertisingPayload.advertiseDataBytes(eddystone))
        assertTrue(AdvertisingPayload.fits(eddystone))

        val iBeacon = ByteArray(23)
        assertFalse(AdvertisingPayload.fits(AdvertiseRequest(manufacturerData = mapOf(0x004C to iBeacon), serviceUuids = listOf(custom))))
        assertEquals(27, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(connectable = false, manufacturerData = mapOf(0x004C to iBeacon))))
    }

    @Test
    fun `device name is not counted because it goes to the scan response`() {
        assertEquals(3 + 18, AdvertisingPayload.advertiseDataBytes(AdvertiseRequest(serviceUuids = listOf(custom), includeDeviceName = true)))
    }
}
