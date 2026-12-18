package kr.co.nucode.ble.peripheral.internal.platform.android

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.AttributeSecurity
import kr.co.nucode.ble.peripheral.LocalCharacteristic

/**
 * `BluetoothGattCharacteristic` 생성자에 넘길 속성 · 권한 비트와 모듈이 붙이는 CCCD 권한. 상수만 쓰므로 JVM 단위 시험에서 대조한다.
 * [cccdPermissions] 가 null 이면 Notify · Indicate 가 없어 CCCD 를 붙이지 않는다.
 */
internal class CharacteristicFlags(val properties: Int, val permissions: Int, val cccdPermissions: Int?)

internal fun LocalCharacteristic.platformFlags(): CharacteristicFlags {
    var properties = 0
    var permissions = 0
    if (CharacteristicProperty.Read in this.properties) {
        properties = properties or BluetoothGattCharacteristic.PROPERTY_READ
        permissions = permissions or when (readSecurity) {
            AttributeSecurity.Open -> BluetoothGattCharacteristic.PERMISSION_READ
            AttributeSecurity.Encrypted -> BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
        }
    }
    val writePermission = when (writeSecurity) {
        AttributeSecurity.Open -> BluetoothGattCharacteristic.PERMISSION_WRITE
        AttributeSecurity.Encrypted -> BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
    }
    if (CharacteristicProperty.WriteWithResponse in this.properties) {
        properties = properties or BluetoothGattCharacteristic.PROPERTY_WRITE
        permissions = permissions or writePermission
    }
    if (CharacteristicProperty.WriteWithoutResponse in this.properties) {
        properties = properties or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        permissions = permissions or writePermission
    }
    if (CharacteristicProperty.Notify in this.properties) properties = properties or BluetoothGattCharacteristic.PROPERTY_NOTIFY
    if (CharacteristicProperty.Indicate in this.properties) properties = properties or BluetoothGattCharacteristic.PROPERTY_INDICATE
    val subscribable = CharacteristicProperty.Notify in this.properties || CharacteristicProperty.Indicate in this.properties
    val cccdPermissions = if (!subscribable) {
        null
    } else {
        when (subscribeSecurity) {
            AttributeSecurity.Open -> BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            AttributeSecurity.Encrypted -> BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        }
    }
    return CharacteristicFlags(properties, permissions, cccdPermissions)
}
