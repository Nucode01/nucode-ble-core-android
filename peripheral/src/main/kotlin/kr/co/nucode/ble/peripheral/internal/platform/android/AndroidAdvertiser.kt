package kr.co.nucode.ble.peripheral.internal.platform.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult
import kr.co.nucode.ble.peripheral.internal.port.AdvertiserPort
import kr.co.nucode.ble.peripheral.internal.port.StartCall

/**
 * [AdvertiserPort] 의 Android legacy 광고 구현. 광고 하나와 그 콜백을 소유한다.
 * 간격 · TX power 값 · extended 는 P3(AdvertisingSet)다. 설정은 OS 기본값(BALANCED, MEDIUM)이다.
 */
@SuppressLint("MissingPermission")
internal class AndroidAdvertiser(private val adapter: () -> BluetoothAdapter?) : AdvertiserPort {
    @Volatile
    private var active: AdvertiseCallback? = null

    override fun start(request: AdvertiseRequest, onResult: (AdvertiseResult) -> Unit): StartCall {
        val bluetooth = adapter() ?: return StartCall.AdapterUnavailable
        if (!bluetooth.isEnabled) return StartCall.AdapterUnavailable
        val advertiser = bluetooth.bluetoothLeAdvertiser ?: return StartCall.Unsupported
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = onResult(AdvertiseResult.Started)
            override fun onStartFailure(errorCode: Int) = onResult(AdvertiseResult.Failed(errorCode))
        }
        val settings = AdvertiseSettings.Builder()
            .setConnectable(request.connectable)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder().apply {
            request.serviceUuids.forEach { addServiceUuid(ParcelUuid(it.value)) }
            request.manufacturerData.forEach { (id, bytes) -> addManufacturerData(id, bytes) }
            request.serviceData.forEach { (uuid, bytes) -> addServiceData(ParcelUuid(uuid.value), bytes) }
            setIncludeTxPowerLevel(request.includeTxPowerLevel)
            setIncludeDeviceName(false)
        }.build()
        val scanResponse = if (request.includeDeviceName) AdvertiseData.Builder().setIncludeDeviceName(true).build() else null
        return try {
            active = callback
            advertiser.startAdvertising(settings, data, scanResponse, callback)
            StartCall.Accepted
        } catch (_: SecurityException) {
            active = null
            StartCall.PermissionDenied
        } catch (_: IllegalStateException) {
            // 확인과 호출 사이에 블루투스가 꺼졌다.
            active = null
            StartCall.AdapterUnavailable
        }
    }

    override fun stop() {
        val callback = active ?: return
        active = null
        runCatching { adapter()?.bluetoothLeAdvertiser?.stopAdvertising(callback) }
    }
}
