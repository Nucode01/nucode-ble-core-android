package kr.co.nucode.ble.sample

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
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
import kr.co.nucode.ble.peripheral.AttributeSecurity
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * 속성 암호화 권한의 Android 대상. 상대는 페어링하지 않은 iPhone central 이다(사람 없이 하는 단계).
 * sec 서비스에 A(Read + Write + Notify, 읽기 · 쓰기 Encrypted, 값 A0), B(Read + Notify, 읽기 · 구독 Encrypted, 값 B0),
 * C(Read + Notify, 모두 Open, 값 C0, 대조군)를 올리고 광고하며 기다린다.
 * 보는 것: central 의 read · write · 구독에 OS 페어링 요청이 뜨는지, 모듈 Read · Write 사건과 구독이 오지 않는지. 페어링 창은 누르지 않는다.
 * 사건은 logcat 태그 [TAG] 에 `+<ms> <흐름> <값>` 으로 남긴다. 판정은 하지 않는다(상대 기록과 함께 본다).
 * 인자 `securityTarget=true` 일 때만 돈다. 기다림은 `securityTargetSeconds`(기본 90).
 */
class PeripheralSecurityTargetTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 600_000)
    fun serveEncryptedCharacteristics(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e securityTarget true to run (waits for an unpaired central)", args.getString("securityTarget") == "true")
        val seconds = args.getString("securityTargetSeconds")?.toLong() ?: DEFAULT_SECONDS
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        val service = LocalService(
            SecurityCheck.SEC,
            listOf(
                LocalCharacteristic(
                    SecurityCheck.SEC_A,
                    setOf(CharacteristicProperty.Read, CharacteristicProperty.WriteWithResponse, CharacteristicProperty.Notify),
                    value = byteArrayOf(0xA0.toByte()),
                    readSecurity = AttributeSecurity.Encrypted,
                    writeSecurity = AttributeSecurity.Encrypted,
                ),
                LocalCharacteristic(
                    SecurityCheck.SEC_B,
                    setOf(CharacteristicProperty.Read, CharacteristicProperty.Notify),
                    value = byteArrayOf(0xB0.toByte()),
                    readSecurity = AttributeSecurity.Encrypted,
                    subscribeSecurity = AttributeSecurity.Encrypted,
                ),
                LocalCharacteristic(
                    SecurityCheck.SEC_C,
                    setOf(CharacteristicProperty.Read, CharacteristicProperty.Notify),
                    value = byteArrayOf(0xC0.toByte()),
                ),
            ),
        )
        fun symbol(uuid: BleUuid) = when (uuid) {
            SecurityCheck.SEC_A -> "sec.a"
            SecurityCheck.SEC_B -> "sec.b"
            SecurityCheck.SEC_C -> "sec.c"
            else -> uuid.toString()
        }

        val peripheral = AndroidBlePeripheralFactory.create(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val start = SystemClock.elapsedRealtime()
        fun log(flow: String, value: Any?) = Log.i(TAG, "+${SystemClock.elapsedRealtime() - start} $flow $value")
        val unwatch = SecurityCheck.watchPairing(context) { step, value -> log(step, value) }
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.advertisingState.collect { log("advertising", it) } }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peripheral.centrals.collect { list -> log("centrals", list.map { "${it.id} subscribed=${it.subscriptions.map { s -> symbol(s.characteristicUuid) }}" }) }
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peripheral.events.collect { event ->
                    log("event", when (event) {
                        is PeripheralEvent.Write -> "Write ${symbol(event.characteristic.characteristicUuid)} ${event.value.size}B"
                        is PeripheralEvent.Read -> "Read ${symbol(event.characteristic.characteristicUuid)}"
                        else -> event.toString()
                    })
                }
            }
            awaitAdapterReady(peripheral.adapterState)
            peripheral.addService(service)
            peripheral.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service.uuid)))
            log("ready", "service ${service.uuid.value} waiting ${seconds}s")
            delay(seconds * 1_000)
            log("done", "waited ${seconds}s")
        } finally {
            unwatch()
            peripheral.close()
            scope.cancel()
        }
    }

    private companion object {
        const val TAG = "BlePeripheralSecurity"
        const val DEFAULT_SECONDS = 90L
    }
}
