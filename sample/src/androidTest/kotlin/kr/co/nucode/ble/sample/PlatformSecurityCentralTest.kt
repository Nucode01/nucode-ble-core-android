package kr.co.nucode.ble.sample

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * 속성 암호화 권한 확인에서 iOS 대상과 짝을 이루는 Android central. ble-core 를 거치지 않고 BluetoothGatt 로 해 GATT status 를 그대로 남긴다.
 * 순서: sec 스캔 → 연결 → 탐색 → A read → A write(응답 있음) → B CCCD 에 01 00 쓰기 → B read → C(대조군) CCCD 에 01 00 쓰기 → 끊기.
 * C 는 앞의 페어링 요청 뒤에 오므로, B 구독이 막혀 페어링이 진행 중이면 C 결과도 그 영향을 받을 수 있다.
 * 페어링 요청과 본딩 상태 바뀜은 내내 남긴다. 페어링 창은 누르지 않는다. 시작 전 본딩이 있으면 남기고 지우지 않는다.
 * 결과 줄은 logcat 태그 [TAG] 에 `PROBE|android|securityCentral|<ms>|<단계>|<결과>`. 인자 `securityCentral=true` 일 때만 돈다.
 */
@SuppressLint("MissingPermission")
class PlatformSecurityCentralTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    private val start = SystemClock.elapsedRealtime()

    private fun line(step: String, value: Any?) {
        Log.i(TAG, "PROBE|android|securityCentral|${SystemClock.elapsedRealtime() - start}|$step|$value")
    }

    @Test(timeout = 300_000)
    fun accessEncryptedCharacteristicsUnpaired(): Unit = runBlocking {
        assumeTrue(
            "Pass -e securityCentral true to run (unpaired central for the attribute security check)",
            InstrumentationRegistry.getArguments().getString("securityCentral") == "true",
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val unwatch = SecurityCheck.watchPairing(context, ::line)
        try {
            val device = scan(adapter.bluetoothLeScanner) ?: return@runBlocking line("scan", "none")
            line("scan", "found ${device.address}")
            // iPhone 은 주소를 바꾸므로 주소로 찾지 못한 본딩도 있을 수 있다. 본딩 목록 크기를 함께 남긴다.
            line("bondBefore", "${SecurityCheck.bondName(device.bondState)} bondedDevices ${adapter.bondedDevices.size}")
            probe(context, device)
        } finally {
            unwatch()
        }
    }

    private suspend fun probe(context: android.content.Context, device: BluetoothDevice) {
        val events = Channel<Pair<String, Int>>(Channel.UNLIMITED)
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> events.trySend("connected" to status)
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        line("link", "disconnected status ${hex(status)}")
                        events.trySend("disconnected" to status)
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                events.trySend("discovered" to status)
            }

            @Deprecated("API 33 미만 경로")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                line("readValue", characteristic.value?.joinToString("") { "%02X".format(it) })
                events.trySend("read" to status)
            }

            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                line("readValue", value.joinToString("") { "%02X".format(it) })
                events.trySend("read" to status)
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.trySend("write" to status)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                events.trySend("descriptorWrite" to status)
            }
        }

        /** [name] 사건 하나를 기다린다. 끊기면 그 status 로, 시간이 지나면 null. */
        suspend fun await(name: String): Int? = withTimeoutOrNull(STEP_TIMEOUT_MS) {
            var result: Int? = null
            while (result == null) {
                val (event, status) = events.receive()
                if (event == name) result = status
                if (event == "disconnected") throw Disconnected(status)
            }
            result
        }

        /** 한 단계. 호출이 거절되면 `call false`, 끊기면 `disconnected`. 끊겼으면 false 를 돌려 나머지를 건너뛴다. */
        suspend fun step(step: String, event: String, call: () -> Boolean): Boolean = try {
            if (!call()) {
                line(step, "call false")
                true
            } else {
                val status = await(event)
                line(step, status?.let { "status ${hex(it)}" } ?: "timeout")
                true
            }
        } catch (e: Disconnected) {
            line(step, "disconnected status ${hex(e.status)}")
            false
        }

        val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            if (!step("connect", "connected") { true }) return
            if (!step("discover", "discovered") { gatt.discoverServices() }) return
            val service = gatt.getService(SecurityCheck.SEC.value)
            val a = service?.getCharacteristic(SecurityCheck.SEC_A.value)
            val b = service?.getCharacteristic(SecurityCheck.SEC_B.value)
            val c = service?.getCharacteristic(SecurityCheck.SEC_C.value)
            val cccd = b?.getDescriptor(SecurityCheck.CCCD)
            val cccdC = c?.getDescriptor(SecurityCheck.CCCD)
            line("services", "sec ${service != null} a ${a != null} b ${b != null} b.cccd ${cccd != null} c ${c != null} c.cccd ${cccdC != null}")
            if (a == null || b == null) return

            if (!step("readA", "read") { gatt.readCharacteristic(a) }) return
            if (!step("writeA", "write") { write(gatt, a, byteArrayOf(0xA1.toByte())) }) return
            if (cccd == null) {
                line("subscribeB", "no cccd")
            } else {
                gatt.setCharacteristicNotification(b, true)
                if (!step("subscribeB", "descriptorWrite") { writeDescriptor(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }) return
            }
            if (!step("readB", "read") { gatt.readCharacteristic(b) }) return
            if (c == null || cccdC == null) {
                line("subscribeC", "no c or cccd")
            } else {
                gatt.setCharacteristicNotification(c, true)
                if (!step("subscribeC", "descriptorWrite") { writeDescriptor(gatt, cccdC, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }) return
            }
            line("bondAfter", SecurityCheck.bondName(device.bondState))
        } finally {
            gatt.disconnect()
            gatt.close()
            line("disconnect", "ok")
        }
    }

    private fun write(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.setValue(value)
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }

    private fun writeDescriptor(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.setValue(value)
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }

    /** sec 서비스 UUID 로 찾은 첫 기기. [STEP_TIMEOUT_MS] 안에 못 찾으면 null. */
    private suspend fun scan(scanner: BluetoothLeScanner): BluetoothDevice? {
        val hits = Channel<BluetoothDevice>(Channel.CONFLATED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                hits.trySend(result.device)
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SecurityCheck.SEC.value)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        return try {
            withTimeoutOrNull(STEP_TIMEOUT_MS) { hits.receive() }
        } finally {
            scanner.stopScan(callback)
        }
    }

    private class Disconnected(val status: Int) : Exception()

    private companion object {
        const val TAG = "BlePlatformSecurity"
        const val STEP_TIMEOUT_MS = 30_000L

        fun hex(status: Int) = "$status (0x${"%02X".format(status)})"
    }
}
