package kr.co.nucode.ble.sample

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.peripheral.contract.patternBytes
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * peripheral 512 초과 쓰기 확인의 Android 상대 central. ble-core 를 거치지 않고 BluetoothGatt 로 lab.rx 에 600바이트(i mod 256)를
 * WRITE_TYPE_DEFAULT 로 쓴다(MTU 를 요청하지 않으므로 long write 가 된다). onCharacteristicWrite status 를 남긴다(기대 13 = 0x0D).
 * 결과 줄은 logcat 태그 [TAG] 의 `RESULT|<단계>|…`. 인자 `longWrite=true` 일 때만 돈다.
 * 주의: Android 13+ 의 writeCharacteristic 은 512 초과 값을 보내기 전에 거절할 수 있다. 그때는 `write|rejected locally` 가 남는다.
 * 보내기 전 거절과 상대 응답을 가르려고 쓰기 호출부터 콜백까지의 시간(ms)도 남긴다.
 */
@SuppressLint("MissingPermission")
class PlatformLongWriteCentralTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    private val results = DeviceCheckResults(TAG)

    @Test(timeout = 180_000)
    fun longWriteStatus(): Unit = runBlocking {
        assumeTrue("Pass -e longWrite true to run (platform central for the over-512 write check)", InstrumentationRegistry.getArguments().getString("longWrite") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val device = scan(adapter.bluetoothLeScanner) ?: return@runBlocking results.line("scan", "none")
        results.line("scan", "found")

        val connected = CompletableDeferred<Int>()
        val discovered = CompletableDeferred<Int>()
        val written = CompletableDeferred<Int>()
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) connected.complete(status)
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    results.line("link", "disconnected status $status")
                    connected.complete(-1)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                discovered.complete(status)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                // 이 시험은 MTU 를 요청하지 않는다. 상대가 교환을 시작하면 여기로 온다.
                results.line("mtu", "changed by peer $mtu status $status")
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                written.complete(status)
            }
        }
        val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            val linkStatus = withTimeoutOrNull(STEP_TIMEOUT_MS) { connected.await() }
            if (linkStatus != 0) return@runBlocking results.line("connect", "fail ${linkStatus ?: "timeout"}")
            results.line("connect", "ok")
            results.line("mtu", "not requested (default 23)")
            gatt.discoverServices()
            val discoverStatus = withTimeoutOrNull(STEP_TIMEOUT_MS) { discovered.await() }
            val rx = gatt.getService(DeviceCheckResults.LAB.value)?.getCharacteristic(DeviceCheckResults.LAB_RX.value)
            if (discoverStatus != 0 || rx == null) return@runBlocking results.line("discover", "fail status ${discoverStatus ?: "timeout"} lab.rx ${rx != null}")
            results.line("discover", "ok lab.rx found")

            val value = patternBytes(WRITE_BYTES)
            val start = SystemClock.elapsedRealtime()
            val accepted = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(rx, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT).let { "returned $it" }
                } else {
                    @Suppress("DEPRECATION")
                    rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    rx.setValue(value)
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(rx).let { "returned $it" }
                }
            } catch (e: IllegalArgumentException) {
                return@runBlocking results.line("write", "rejected locally ${e::class.java.simpleName}: ${e.message}")
            }
            results.line("write", "$WRITE_BYTES bytes WRITE_TYPE_DEFAULT $accepted")
            val status = withTimeoutOrNull(STEP_TIMEOUT_MS) { written.await() }
            val ms = SystemClock.elapsedRealtime() - start
            results.line("writeStatus", status?.let { "$it (0x${"%02X".format(it)}) after ${ms}ms" } ?: "timeout after ${ms}ms")
        } finally {
            gatt.disconnect()
            gatt.close()
            results.line("disconnect", "ok")
        }
    }

    /** 서비스 UUID 로 찾은 첫 기기. [STEP_TIMEOUT_MS] 안에 못 찾으면 null. */
    private suspend fun scan(scanner: android.bluetooth.le.BluetoothLeScanner): BluetoothDevice? {
        val hits = Channel<BluetoothDevice>(Channel.CONFLATED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                hits.trySend(result.device)
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(DeviceCheckResults.LAB.value)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        return try {
            withTimeoutOrNull(STEP_TIMEOUT_MS) { hits.receive() }
        } finally {
            scanner.stopScan(callback)
        }
    }

    private companion object {
        const val TAG = "BlePlatformLongWrite"
        const val WRITE_BYTES = 600
        const val STEP_TIMEOUT_MS = 30_000L
    }
}
