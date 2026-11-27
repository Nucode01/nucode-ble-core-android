package kr.co.nucode.ble.sample

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * coverage.json `peripheral.request-errors` 의 Android 대상. 상대는 iOS 프로브(CoreBluetooth central)이고 사례를 보낸다.
 * 이 시험은 판정하지 않는다. lab 서비스(gatt/lab.json UUID)에 읽기 속성이 없는 `lab.wo` 를 더해 올리고, 광고하며 기다리는 동안
 * 사건을 logcat 태그 [TAG] 에 `+<ms> <흐름> <값>` 으로 남긴다. 사례가 기대한 ATT status 인지는 상대 프로브 기록과 맞춰 본다.
 * 인자 `requestErrors=true` 일 때만 돈다. 기다림은 `requestErrorsSeconds`(기본 90).
 */
class PeripheralRequestErrorsTargetTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 600_000)
    fun serveRequestErrorCases(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e requestErrors true to run (waits for the iOS RequestErrorsProbe)", args.getString("requestErrors") == "true")
        val seconds = args.getString("requestErrorsSeconds")?.toLong() ?: DEFAULT_SECONDS

        val lab = roleRepository().gatts.getValue("lab")
        val base = lab.localService("lab")
        // 계약 gatt 파일에는 없는, 이 확인에만 쓰는 characteristic. read 속성이 없어 읽기가 ATT 0x02 로 거절돼야 한다.
        val writeOnly = LocalCharacteristic(uuid = WRITE_ONLY_UUID, properties = setOf(CharacteristicProperty.WriteWithResponse))
        val service = LocalService(base.uuid, base.characteristics + writeOnly)
        fun symbol(uuid: BleUuid) = if (uuid == WRITE_ONLY_UUID) "lab.wo" else lab.characteristics.entries.firstOrNull { it.value.uuid == uuid }?.key ?: uuid.toString()

        val peripheral = AndroidBlePeripheralFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val start = SystemClock.elapsedRealtime()
        fun log(flow: String, value: Any?) = Log.i(TAG, "+${SystemClock.elapsedRealtime() - start} $flow $value")
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.advertisingState.collect { log("advertising", it) } }
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.centrals.collect { log("centrals", it.size) } }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peripheral.events.collect { event ->
                    log("event", when (event) {
                        is PeripheralEvent.Write -> "Write ${symbol(event.characteristic.characteristicUuid)} ${event.value.size} withResponse=${event.withResponse}"
                        is PeripheralEvent.Read -> "Read ${symbol(event.characteristic.characteristicUuid)}"
                        is PeripheralEvent.ErrorResponded ->
                            "ErrorResponded ${event.characteristic?.let { symbol(it.characteristicUuid) } ?: event.descriptor} ${"%02X".format(event.status)}"
                        else -> event.toString()
                    })
                }
            }
            awaitAdapterReady(peripheral.adapterState)
            peripheral.addService(service)
            peripheral.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service.uuid)))
            log("ready", "service ${service.uuid.value} chars ${service.characteristics.map { "${symbol(it.uuid)}=${it.uuid.value}" }} waiting ${seconds}s")
            delay(seconds * 1_000)
            log("done", "waited ${seconds}s")
        } finally {
            peripheral.close()
            scope.cancel()
        }
    }

    private companion object {
        const val TAG = "BlePeripheralRequestErrors"
        const val DEFAULT_SECONDS = 90L
        val WRITE_ONLY_UUID = BleUuid(UUID.fromString("c3a70003-5b1e-4f7a-9c2d-37a1b2c3d400"))
    }
}
