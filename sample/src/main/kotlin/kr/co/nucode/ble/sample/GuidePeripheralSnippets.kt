@file:Suppress("unused")

package kr.co.nucode.ble.sample

/*
 * guide/recipes/peripheral.md 의 Kotlin 코드 블록 컴파일 검증본.
 *
 * `// region guide:<이름>` 과 `// endregion` 사이가 문서의 코드 블록과 글자 그대로 같다.
 * 문서의 예시를 고치면 여기를 같이 고치고 `./gradlew :sample:assembleDebug` 로 확인한다.
 * 공개 API(kr.co.nucode.ble, kr.co.nucode.ble.peripheral, kr.co.nucode.ble.peripheral.android)만 쓴다.
 */

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory

// region guide:peripheral-permissions
/** peripheral 이 런타임에 요청할 권한(앱 targetSdk 31 이상 기준). Android 11 이하는 요청할 것이 없습니다. */
fun peripheralPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        emptyArray()
    }
// endregion

// region guide:peripheral-refs
// 예시 UUID 입니다. 앱의 UUID 로 바꿔 쓰세요.
val ECHO_SERVICE = BleUuid(UUID.fromString("7a1e0001-3c4d-4e5f-8a9b-0c1d2e3f4a5b"))
val ECHO_TX = BleUuid(UUID.fromString("7a1e0002-3c4d-4e5f-8a9b-0c1d2e3f4a5b")) // 폰 → central (Read, Notify)
val ECHO_RX = BleUuid(UUID.fromString("7a1e0003-3c4d-4e5f-8a9b-0c1d2e3f4a5b")) // central → 폰 (Write)
val ECHO_TX_REF = LocalCharacteristicRef(ECHO_SERVICE, ECHO_TX)
// endregion

// region guide:peripheral-start
/** 서비스를 등록하고 광고를 시작합니다. 실패는 BleException 으로 올라옵니다. */
suspend fun startEchoServer(context: Context): BlePeripheral {
    val peripheral = AndroidBlePeripheralFactory.create(context)
    try {
        peripheral.addService(
            LocalService(
                ECHO_SERVICE,
                listOf(
                    LocalCharacteristic(
                        uuid = ECHO_TX,
                        properties = setOf(CharacteristicProperty.Read, CharacteristicProperty.Notify),
                        value = "hello".encodeToByteArray(),
                    ),
                    LocalCharacteristic(
                        uuid = ECHO_RX,
                        properties = setOf(CharacteristicProperty.WriteWithResponse, CharacteristicProperty.WriteWithoutResponse),
                    ),
                ),
            ),
        )
        peripheral.startAdvertising(
            AdvertiseRequest(
                serviceUuids = listOf(ECHO_SERVICE),
                includeDeviceName = true, // 이름은 scan response 에 실립니다
            ),
        )
    } catch (e: BleException) {
        peripheral.close()
        throw e
    }
    return peripheral
}
// endregion

// region guide:peripheral-events
/** 받은 요청을 기록하고, RX 에 쓴 값을 TX 로 되돌려 보냅니다. */
fun CoroutineScope.echoWrites(peripheral: BlePeripheral): Job = launch {
    peripheral.events.collect { event ->
        when (event) {
            is PeripheralEvent.Write -> if (event.characteristic.characteristicUuid == ECHO_RX) {
                sendToSubscribers(peripheral, event.value)
            }
            is PeripheralEvent.Subscribed -> Log.i("ble", "${event.central.value} 구독")
            is PeripheralEvent.ErrorResponded -> Log.w("ble", "오류 응답 status=${event.status}")
            is PeripheralEvent.ServiceRestoreFailed -> Log.w("ble", "재등록 실패 ${event.failure.code.value}")
            else -> Unit
        }
    }
}
// endregion

// region guide:peripheral-notify
/** 값을 바꾸고 구독한 central 모두에게 보냅니다. */
suspend fun sendToSubscribers(peripheral: BlePeripheral, value: ByteArray) {
    try {
        val result = peripheral.notify(ECHO_TX_REF, value)
        result.failed.forEach { (central, failure) -> Log.w("ble", "${central.value} 보내기 실패 ${failure.code.value}") }
    } catch (e: BleException) {
        if (e.failure.code == FailureCode.PAYLOAD_TOO_LARGE) {
            // 대상 중 한 central 의 maxNotifyLength 라도 넘었습니다. 아무에게도 보내지 않았고 값도 그대로입니다.
            Log.w("ble", "너무 김: ${value.size}B, 한도 ${peripheral.centrals.value.minOfOrNull { it.maxNotifyLength }}")
        } else {
            throw e
        }
    }
}
// endregion

// region guide:peripheral-close
/** 광고를 멈추고 서버를 닫습니다. 닫은 객체는 다시 쓰지 못하므로 다시 열 때는 새로 만듭니다. */
fun stopEchoServer(peripheral: BlePeripheral, receiver: Job) {
    receiver.cancel()
    peripheral.close()
}
// endregion
