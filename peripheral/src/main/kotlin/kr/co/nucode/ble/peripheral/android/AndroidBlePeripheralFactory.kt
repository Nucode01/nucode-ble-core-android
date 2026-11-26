package kr.co.nucode.ble.peripheral.android

import android.content.Context
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.internal.PeripheralRuntime
import kr.co.nucode.ble.peripheral.internal.platform.android.AndroidAdvertiser
import kr.co.nucode.ble.peripheral.internal.platform.android.AndroidGattServer
import kr.co.nucode.ble.peripheral.internal.platform.android.AndroidPeripheralAdapter

/** Android [BlePeripheral] 을 만든다. 실패하지 않는다. 권한과 블루투스 상태는 명령 때 본다. */
public object AndroidBlePeripheralFactory {
    public fun create(context: Context, config: BlePeripheralConfig = BlePeripheralConfig()): BlePeripheral {
        val appContext = context.applicationContext
        val adapter = AndroidPeripheralAdapter(appContext)
        return PeripheralRuntime(
            config = config,
            adapterPort = adapter,
            advertiserPort = AndroidAdvertiser(adapter::bluetoothAdapter),
            serverPort = AndroidGattServer(appContext, adapter::bluetoothManager),
        )
    }
}
