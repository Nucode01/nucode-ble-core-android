package kr.co.nucode.ble.peripheral.internal

import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.CharacteristicProperty.Indicate
import kr.co.nucode.ble.CharacteristicProperty.Notify
import kr.co.nucode.ble.CharacteristicProperty.Read
import kr.co.nucode.ble.CharacteristicProperty.WriteWithResponse
import kr.co.nucode.ble.CharacteristicProperty.WriteWithoutResponse
import kr.co.nucode.ble.peripheral.AttributeSecurity
import kr.co.nucode.ble.peripheral.AttributeSecurity.Encrypted
import kr.co.nucode.ble.peripheral.AttributeSecurity.Open
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.internal.platform.android.platformFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 속성과 보안 값이 Android 권한 비트로 올라가는 규칙(peripheral-api.md §5.1 권한). 기대값은 android.bluetooth 공개 상수 값이다. */
class CharacteristicSecurityTest {
    private val uuid = BleUuid(UUID.fromString("c3a70010-5b1e-4f7a-9c2d-37a1b2c3d400"))

    private fun permissions(properties: Set<CharacteristicProperty>, read: AttributeSecurity = Open, write: AttributeSecurity = Open) =
        LocalCharacteristic(uuid, properties, readSecurity = read, writeSecurity = write).platformFlags().permissions

    @Test
    fun `defaults stay open`() {
        val c = LocalCharacteristic(uuid, setOf(Read, WriteWithResponse))
        assertEquals(Open, c.readSecurity)
        assertEquals(Open, c.writeSecurity)
        assertEquals(Open, c.subscribeSecurity)
        assertEquals(PERMISSION_READ or PERMISSION_WRITE, c.platformFlags().permissions)
    }

    @Test
    fun `every property and security combination maps to the expected permission bits`() {
        val all = listOf(Read, WriteWithResponse, WriteWithoutResponse, Notify, Indicate)
        val subsets = (0 until (1 shl all.size)).map { mask -> all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet() }
        for (props in subsets) for (read in AttributeSecurity.entries) for (write in AttributeSecurity.entries) {
            var expected = 0
            if (Read in props) expected = expected or if (read == Encrypted) PERMISSION_READ_ENCRYPTED else PERMISSION_READ
            if (WriteWithResponse in props || WriteWithoutResponse in props) {
                expected = expected or if (write == Encrypted) PERMISSION_WRITE_ENCRYPTED else PERMISSION_WRITE
            }
            assertEquals("$props read=$read write=$write", expected, permissions(props, read, write))
        }
    }

    @Test
    fun `subscribe security sets the module CCCD permissions only when subscribable`() {
        val all = listOf(Read, WriteWithResponse, WriteWithoutResponse, Notify, Indicate)
        val subsets = (0 until (1 shl all.size)).map { mask -> all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet() }
        for (props in subsets) for (subscribe in AttributeSecurity.entries) {
            val expected = when {
                Notify !in props && Indicate !in props -> null
                subscribe == Encrypted -> PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED
                else -> PERMISSION_READ or PERMISSION_WRITE
            }
            val flags = LocalCharacteristic(uuid, props, subscribeSecurity = subscribe).platformFlags()
            assertEquals("$props subscribe=$subscribe", expected, flags.cccdPermissions)
        }
    }

    @Test
    fun `read and write security leave the CCCD open`() {
        val flags = LocalCharacteristic(uuid, setOf(Read, WriteWithResponse, Notify), readSecurity = Encrypted, writeSecurity = Encrypted).platformFlags()
        assertEquals(PERMISSION_READ or PERMISSION_WRITE, flags.cccdPermissions)
    }

    @Test
    fun `security without the matching property is ignored`() {
        assertEquals(PERMISSION_READ, permissions(setOf(Read), write = Encrypted))
        assertEquals(PERMISSION_WRITE, permissions(setOf(WriteWithoutResponse), read = Encrypted))
        assertEquals(0, permissions(setOf(Notify), read = Encrypted, write = Encrypted))
        val readOnly = LocalCharacteristic(uuid, setOf(Read), subscribeSecurity = Encrypted).platformFlags()
        assertEquals(PERMISSION_READ, readOnly.permissions)
        assertEquals(null, readOnly.cccdPermissions)
    }

    @Test
    fun `security does not change the property bits`() {
        val props = setOf(Read, WriteWithResponse, Notify)
        val open = LocalCharacteristic(uuid, props).platformFlags().properties
        val encrypted = LocalCharacteristic(uuid, props, readSecurity = Encrypted, writeSecurity = Encrypted, subscribeSecurity = Encrypted)
            .platformFlags().properties
        assertEquals(open, encrypted)
    }

    @Test
    fun `security takes part in equality`() {
        val open = LocalCharacteristic(uuid, setOf(Read))
        assertEquals(open, LocalCharacteristic(uuid, setOf(Read), readSecurity = Open))
        assertNotEquals(open, LocalCharacteristic(uuid, setOf(Read), readSecurity = Encrypted))
        assertNotEquals(open, LocalCharacteristic(uuid, setOf(Read), writeSecurity = Encrypted))
        assertNotEquals(open, LocalCharacteristic(uuid, setOf(Read), subscribeSecurity = Encrypted))
    }

    private companion object {
        // android.bluetooth.BluetoothGattCharacteristic · BluetoothGattDescriptor 의 공개 상수 값(두 클래스가 같다).
        const val PERMISSION_READ = 0x01
        const val PERMISSION_READ_ENCRYPTED = 0x02
        const val PERMISSION_WRITE = 0x10
        const val PERMISSION_WRITE_ENCRYPTED = 0x20
    }
}
