package kr.co.nucode.ble.peripheral.internal.platform.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort
import kr.co.nucode.ble.peripheral.internal.port.OpenResult
import kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks

/**
 * [GattServerPort] 의 Android 구현. `BluetoothGattServer` 하나와 central 주소 → `BluetoothDevice` 표를 소유한다.
 * characteristic 값은 플랫폼 객체에 넣지 않는다. 값과 응답은 모듈이 정한다.
 */
@SuppressLint("MissingPermission")
internal class AndroidGattServer(
    private val context: Context,
    private val manager: () -> BluetoothManager?,
) : GattServerPort {
    @Volatile
    private var server: BluetoothGattServer? = null
    private val devices = ConcurrentHashMap<String, BluetoothDevice>()

    override fun open(callbacks: ServerCallbacks): OpenResult {
        val bluetooth = manager() ?: return OpenResult.AdapterUnavailable
        if (bluetooth.adapter?.isEnabled != true) return OpenResult.AdapterUnavailable
        val opened = try {
            bluetooth.openGattServer(context, Router(callbacks))
        } catch (_: SecurityException) {
            return OpenResult.PermissionDenied
        } ?: return OpenResult.AdapterUnavailable
        server = opened
        return OpenResult.Opened
    }

    override fun close() {
        val current = server ?: return
        server = null
        devices.clear()
        runCatching { current.close() }
    }

    override fun addService(service: LocalService): Boolean {
        val current = server ?: return false
        return runCatching { current.addService(service.toPlatform()) }.getOrDefault(false)
    }

    override fun removeService(uuid: BleUuid) {
        val current = server ?: return
        runCatching { current.getService(uuid.value)?.let(current::removeService) }
    }

    override fun clearServices() {
        runCatching { server?.clearServices() }
    }

    override fun sendResponse(central: CentralId, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
        val device = devices[central.value] ?: return
        runCatching { server?.sendResponse(device, requestId, status, offset, value) }
    }

    override fun notify(central: CentralId, characteristic: LocalCharacteristicRef, value: ByteArray, confirm: Boolean): Int {
        val current = server ?: return ERROR_DEVICE_NOT_CONNECTED
        val device = devices[central.value] ?: return ERROR_DEVICE_NOT_CONNECTED
        val platform = current.getService(characteristic.serviceUuid.value)?.getCharacteristic(characteristic.characteristicUuid.value)
            ?: return GattServerPort.LEGACY_REJECTED
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                current.notifyCharacteristicChanged(device, platform, confirm, value)
            } else {
                @Suppress("DEPRECATION")
                platform.value = value
                @Suppress("DEPRECATION")
                if (current.notifyCharacteristicChanged(device, platform, confirm)) 0 else GattServerPort.LEGACY_REJECTED
            }
        } catch (_: SecurityException) {
            ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION
        } catch (_: IllegalArgumentException) {
            GattServerPort.LEGACY_REJECTED
        }
    }

    private fun LocalService.toPlatform(): BluetoothGattService {
        val service = BluetoothGattService(uuid.value, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        characteristics.forEach { local ->
            var properties = 0
            var permissions = 0
            if (CharacteristicProperty.Read in local.properties) {
                properties = properties or BluetoothGattCharacteristic.PROPERTY_READ
                permissions = permissions or BluetoothGattCharacteristic.PERMISSION_READ
            }
            if (CharacteristicProperty.WriteWithResponse in local.properties) {
                properties = properties or BluetoothGattCharacteristic.PROPERTY_WRITE
                permissions = permissions or BluetoothGattCharacteristic.PERMISSION_WRITE
            }
            if (CharacteristicProperty.WriteWithoutResponse in local.properties) {
                properties = properties or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                permissions = permissions or BluetoothGattCharacteristic.PERMISSION_WRITE
            }
            if (CharacteristicProperty.Notify in local.properties) properties = properties or BluetoothGattCharacteristic.PROPERTY_NOTIFY
            if (CharacteristicProperty.Indicate in local.properties) properties = properties or BluetoothGattCharacteristic.PROPERTY_INDICATE
            val characteristic = BluetoothGattCharacteristic(local.uuid.value, properties, permissions)
            local.descriptors.forEach { descriptor ->
                characteristic.addDescriptor(BluetoothGattDescriptor(descriptor.uuid.value, BluetoothGattDescriptor.PERMISSION_READ))
            }
            // CCCD 가 없으면 central 의 구독이 ATT 0x0A 로 실패한다(기기 확인 5). 구독 값은 모듈이 central 마다 든다.
            if (CharacteristicProperty.Notify in local.properties || CharacteristicProperty.Indicate in local.properties) {
                characteristic.addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            }
            service.addCharacteristic(characteristic)
        }
        return service
    }

    private inner class Router(private val callbacks: ServerCallbacks) : BluetoothGattServerCallback() {
        private fun BluetoothDevice.id(): CentralId = CentralId(address).also { devices[address] = this }

        private fun BluetoothGattCharacteristic.ref() = LocalCharacteristicRef(BleUuid(service.uuid), BleUuid(uuid))

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val id = device.id()
            val connected = newState == BluetoothProfile.STATE_CONNECTED
            if (!connected) devices.remove(device.address)
            callbacks.onConnectionStateChange(id, connected)
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) =
            callbacks.onServiceAdded(status, BleUuid(service.uuid))

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) =
            callbacks.onCharacteristicReadRequest(device.id(), requestId, offset, characteristic.ref())

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) = callbacks.onCharacteristicWriteRequest(
            device.id(), requestId, characteristic.ref(), preparedWrite, responseNeeded, offset, value?.copyOf() ?: ByteArray(0),
        )

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) =
            callbacks.onDescriptorReadRequest(device.id(), requestId, offset, descriptor.characteristic.ref(), BleUuid(descriptor.uuid))

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) = callbacks.onDescriptorWriteRequest(
            device.id(), requestId, descriptor.characteristic.ref(), BleUuid(descriptor.uuid),
            preparedWrite, responseNeeded, offset, value?.copyOf() ?: ByteArray(0),
        )

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) =
            callbacks.onExecuteWrite(device.id(), requestId, execute)

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = callbacks.onNotificationSent(device.id(), status)

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = callbacks.onMtuChanged(device.id(), mtu)
    }

    private companion object {
        val CCCD: java.util.UUID = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val ERROR_DEVICE_NOT_CONNECTED = 4
        const val ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION = 6
    }
}
