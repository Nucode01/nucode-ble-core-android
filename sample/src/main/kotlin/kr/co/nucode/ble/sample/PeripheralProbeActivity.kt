package kr.co.nucode.ble.sample

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty.Notify
import kr.co.nucode.ble.CharacteristicProperty.Read
import kr.co.nucode.ble.CharacteristicProperty.WriteWithResponse
import kr.co.nucode.ble.CharacteristicProperty.WriteWithoutResponse
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalDescriptor
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory

/**
 * peripheral 모듈 실기기 확인 화면. `adb shell am start -n kr.co.nucode.ble.sample/.PeripheralProbeActivity --es cmd "<명령>;<명령>"`
 * 로 조작하고 결과를 logcat `PeriLib` 에 `PROBE|<ms>|<시각>|<사건>|k=v` 로 남긴다(probes/android/peripheral 과 같은 모양).
 * GATT 표의 UUID 는 probes 의 것과 같아 iPhone 쪽 XCTest(AndroidPeripheralCentralProbe)를 그대로 쓴다.
 */
class PeripheralProbeActivity : Activity() {
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logView = TextView(this).apply { textSize = 10f }
        setContentView(ScrollView(this).apply { addView(logView) })
        PeripheralHost.sink = { line -> runOnUiThread { logView.append(line + "\n") } }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onDestroy() {
        PeripheralHost.sink = null
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        intent?.getStringExtra("cmd")?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach {
            PeripheralHost.run(applicationContext, it)
        }
    }
}

/** 화면보다 오래 사는 peripheral 하나와 명령 순서. 명령은 들어온 순서대로 하나씩 돈다. */
internal object PeripheralHost {
    val SERVICE_A: UUID = UUID.fromString("a7c31000-5c1e-4b6e-9f3a-1d2c3b4a5e60")
    private fun probe(prefix: String): BleUuid = BleUuid(UUID.fromString("$prefix-5c1e-4b6e-9f3a-1d2c3b4a5e60"))
    private val LONG_WRITE = probe("a7c31001")
    private val LONG_READ = probe("a7c31002")
    private val NOTIFY = probe("a7c31003")
    private val NOTIFY_2 = probe("a7c31004")
    private val CONTROL = probe("a7c31005")
    private val SERVICE_B = probe("a7c32000")
    private val NOTIFY_REF = LocalCharacteristicRef(BleUuid(SERVICE_A), NOTIFY)
    private val NOTIFY_2_REF = LocalCharacteristicRef(BleUuid(SERVICE_A), NOTIFY_2)
    private val CONTROL_REF = LocalCharacteristicRef(BleUuid(SERVICE_A), CONTROL)

    /** 앞 2바이트 순번, 나머지 A…Z 반복(probes 와 같은 모양). */
    private fun payload(seq: Int, length: Int): ByteArray =
        ByteArray(length) { i -> if (i == 0) (seq shr 8).toByte() else if (i == 1) seq.toByte() else (65 + (i - 2) % 26).toByte() }

    /** probes 의 GATT 표를 라이브러리로 다시 만든다. 값 최대가 512 라 긴 읽기 값은 512바이트다. */
    private val serviceA = LocalService(
        BleUuid(SERVICE_A),
        listOf(
            LocalCharacteristic(LONG_WRITE, setOf(Read, WriteWithResponse, WriteWithoutResponse)),
            LocalCharacteristic(LONG_READ, setOf(Read), value = payload(0, 512), descriptors = listOf(LocalDescriptor.userDescription("long read"))),
            LocalCharacteristic(NOTIFY, setOf(Read, Notify)),
            LocalCharacteristic(NOTIFY_2, setOf(Notify)),
            LocalCharacteristic(CONTROL, setOf(WriteWithResponse)),
        ),
    )
    private val serviceB = LocalService(
        SERVICE_B,
        listOf(
            LocalCharacteristic(probe("a7c32001"), emptySet()),
            LocalCharacteristic(probe("a7c32002"), setOf(Read), value = byteArrayOf(1, 2)),
            LocalCharacteristic(probe("a7c32003"), setOf(WriteWithResponse)),
        ),
    )

    @Volatile
    var sink: ((String) -> Unit)? = null
    private val start = System.currentTimeMillis()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val order = Mutex()
    private var peripheral: BlePeripheral? = null

    fun log(event: String, vararg fields: Pair<String, Any?>) {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "PROBE|${System.currentTimeMillis() - start}|$time|$event" + fields.joinToString("") { "|${it.first}=${it.second}" }
        Log.i("PeriLib", line)
        sink?.invoke(line)
    }

    fun run(context: Context, line: String) {
        scope.launch {
            order.withLock {
                log("cmd", "line" to line.replace(' ', '_'))
                try {
                    execute(context, line.split(' '))
                } catch (e: BleException) {
                    log("fail", "line" to line.replace(' ', '_'), "code" to e.failure.code.value, "detail" to e.failure.platformDetail)
                }
            }
        }
    }

    private fun obtain(context: Context): BlePeripheral = peripheral ?: AndroidBlePeripheralFactory.create(context).also { p ->
        peripheral = p
        scope.launch { p.adapterState.collect { log("adapter", "state" to it) } }
        scope.launch { p.advertisingState.collect { log("advertising", "state" to it) } }
        scope.launch { p.centrals.collect { log("centrals", "list" to it) } }
        scope.launch {
            p.events.collect { event ->
                log("event", "value" to event)
                // CONTROL 에 쓴 글자는 명령으로 돈다(probes 와 같음).
                if (event is PeripheralEvent.Write && event.characteristic == CONTROL_REF) {
                    event.value.decodeToString().split(';').filter { it.isNotBlank() }.forEach { run(context, it.trim()) }
                }
            }
        }
    }

    private suspend fun execute(context: Context, args: List<String>) {
        when (args[0]) {
            "adv" -> obtain(context).startAdvertising(
                AdvertiseRequest(serviceUuids = listOf(BleUuid(SERVICE_A)), includeDeviceName = args.getOrNull(1) != "noname"),
            )
            "adv-nonconn" -> obtain(context).startAdvertising(AdvertiseRequest(serviceUuids = listOf(BleUuid(SERVICE_A)), connectable = false))
            "adv-big" -> obtain(context).startAdvertising(
                AdvertiseRequest(serviceUuids = listOf(BleUuid(SERVICE_A)), manufacturerData = mapOf(0x0059 to ByteArray(10))),
            )
            "adv-stop" -> obtain(context).stopAdvertising()
            "setup" -> {
                val p = obtain(context)
                p.addService(serviceA)
                p.addService(serviceB)
                log("services", "list" to p.services.value.map { it.uuid.value.toString().substring(0, 8) })
            }
            "services" -> log("services", "list" to obtain(context).services.value.map { it.uuid.value.toString().substring(0, 8) })
            "remove-all" -> obtain(context).removeAllServices()
            // notify <개수> <길이> [burst|paced] [nocccd]: 라이브러리 notify 는 보냄 콜백까지 기다리므로 burst 와 paced 가 같다.
            "notify" -> {
                val p = obtain(context)
                val count = args[1].toInt()
                val length = args[2].toInt()
                val ref = if ("nocccd" in args) NOTIFY_2_REF else NOTIFY_REF
                var sent = 0
                var failed = 0
                val began = System.currentTimeMillis()
                repeat(count) { i ->
                    val r = p.notify(ref, payload(i, length))
                    sent += r.sentTo.size
                    failed += r.failed.size
                    r.failed.forEach { (c, f) -> log("notify-failed", "central" to c.value, "code" to f.code.value) }
                }
                log("notify-end", "count" to count, "length" to length, "sent" to sent, "failed" to failed, "ms" to System.currentTimeMillis() - began)
            }
            "centrals" -> log("centrals", "list" to obtain(context).centrals.value)
            "close" -> {
                peripheral?.close()
                peripheral = null
                log("closed")
            }
            else -> log("unknown", "line" to args.joinToString("_"))
        }
        log("done", "cmd" to args[0])
    }
}
