package kr.co.nucode.ble.peripheral.internal

import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.peripheral.internal.platform.android.PeripheralPermissions
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PeripheralPermissionsTest {
    private val advertise = "android.permission.BLUETOOTH_ADVERTISE"
    private val connect = "android.permission.BLUETOOTH_CONNECT"
    private val legacy = setOf("android.permission.BLUETOOTH", "android.permission.BLUETOOTH_ADMIN")
    private val both = setOf(PeripheralRole.Advertise, PeripheralRole.Server)

    private fun eval(sdk: Int, target: Int = sdk, roles: Set<PeripheralRole> = both, declared: Set<String>, granted: Set<String> = declared) =
        PeripheralPermissions.evaluate(sdk, target, roles, declared) { it in granted }

    @Test
    fun `api 31 plus needs advertise for advertising and connect for the server`() {
        assertNull(eval(31, declared = setOf(advertise, connect)))
        assertEquals(AdapterState.Unauthorized(false), eval(31, declared = setOf(advertise)))
        assertNull(eval(33, roles = setOf(PeripheralRole.Advertise), declared = setOf(advertise)))
        assertEquals(AdapterState.Unauthorized(true), eval(34, declared = setOf(advertise, connect), granted = setOf(advertise)))
        assertNull(eval(34, roles = setOf(PeripheralRole.Advertise), declared = setOf(advertise, connect), granted = setOf(advertise)))
    }

    @Test
    fun `scan and location are never required`() {
        assertNull(eval(34, declared = setOf(advertise, connect)))
        assertNull(eval(29, declared = legacy, granted = emptySet()))
        assertNull(eval(24, declared = legacy, granted = emptySet()))
    }

    @Test
    fun `legacy permissions apply below 31 and to apps targeting below 31`() {
        assertEquals(AdapterState.Unauthorized(false), eval(30, declared = setOf("android.permission.BLUETOOTH")))
        assertNull(eval(34, target = 30, declared = legacy, granted = emptySet()))
        assertEquals(AdapterState.Unauthorized(false), eval(34, target = 30, declared = setOf(advertise, connect)))
    }
}
