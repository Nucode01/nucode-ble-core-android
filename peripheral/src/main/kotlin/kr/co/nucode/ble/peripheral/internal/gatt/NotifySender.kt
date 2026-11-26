package kr.co.nucode.ble.peripheral.internal.gatt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.NotifyResult
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort

/**
 * 알림 대기열의 소유자. 한 번에 하나만 보내고 `onNotificationSent` 를 기다린다(그 전에 다음을 보내면 OS 가 거절한다).
 * 모듈 스레드에서만 불린다.
 */
internal class NotifySender(
    private val port: GattServerPort,
    private val timeoutMillis: Long,
) {
    class Target(val central: CentralId, val confirm: Boolean)

    private val queue = Mutex()
    private var waiting: Pair<CentralId, CompletableDeferred<BleFailure?>>? = null

    /** [abort] 마다 는다. 대기열에 들어온 뒤 끊긴 묶음은 그 원인으로 끝난다. */
    private var abortEpoch = 0
    private var abortFailure: BleFailure? = null

    /**
     * 대기열에 넣는다. 들어온 뒤에는 호출자가 취소돼도 끝까지 간다(central 작업 큐와 같은 규칙).
     * [beforeSend] 는 차례가 왔을 때 값을 바꾸는 데 쓴다. 들어온 뒤 끊겼으면 부르지 않는다.
     */
    suspend fun send(
        ref: LocalCharacteristicRef,
        value: ByteArray,
        targets: List<Target>,
        beforeSend: () -> Unit,
    ): NotifyResult = withContext(NonCancellable) {
        val epoch = abortEpoch
        queue.withLock {
            abortFailure?.takeIf { epoch != abortEpoch }?.let { failure ->
                return@withLock NotifyResult(emptyList(), targets.associate { it.central to failure })
            }
            beforeSend()
            val sent = mutableListOf<CentralId>()
            val failed = LinkedHashMap<CentralId, BleFailure>()
            for (target in targets) {
                val failure = abortFailure.takeIf { epoch != abortEpoch } ?: sendOne(target, ref, value)
                if (failure == null) sent += target.central else failed[target.central] = failure
            }
            NotifyResult(sent, failed)
        }
    }

    private suspend fun sendOne(target: Target, ref: LocalCharacteristicRef, value: ByteArray): BleFailure? {
        val done = CompletableDeferred<BleFailure?>()
        waiting = target.central to done
        val code = port.notify(target.central, ref, value, target.confirm)
        if (code != 0) {
            waiting = null
            return rejected(code)
        }
        val result = withTimeoutOrNull(timeoutMillis) { done.await() }
        waiting = null
        return if (done.isCompleted) result else PeripheralFailures.of(FailureCode.OPERATION_TIMEOUT, message = "onNotificationSent timed out")
    }

    fun onSent(central: CentralId, status: Int) {
        val (id, done) = waiting ?: return
        if (id != central) return
        done.complete(if (status == 0) null else notifyFailed(status, "onNotificationSent"))
    }

    /** 끊긴 central 을 기다리던 알림은 바로 끝낸다. */
    fun onCentralLeft(central: CentralId) {
        val (id, done) = waiting ?: return
        if (id == central) done.complete(PeripheralFailures.of(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED))
    }

    /** 블루투스 꺼짐 · close. 기다리던 것과 이 묶음의 남은 central 을 [failure] 로 끝낸다. */
    fun abort(failure: BleFailure) {
        abortEpoch++
        abortFailure = failure
        waiting?.second?.complete(failure)
    }

    private fun rejected(code: Int): BleFailure = when (code) {
        ERROR_DEVICE_NOT_CONNECTED -> PeripheralFailures.of(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED)
        ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION -> PeripheralFailures.of(
            FailureCode.PERMISSION_DENIED,
            platformDetail = PeripheralFailures.android("android.security", apiOperation = API_NOTIFY),
        )
        GattServerPort.LEGACY_REJECTED -> notifyFailed(null, API_NOTIFY)
        else -> notifyFailed(code, API_NOTIFY)
    }

    private fun notifyFailed(status: Int?, operation: String): BleFailure = PeripheralFailures.of(
        PeripheralFailureCodes.NOTIFY_FAILED,
        platformDetail = PeripheralFailures.android("android.bluetooth.gatt.server", statusCode = status, apiOperation = operation),
    )

    companion object {
        const val API_NOTIFY = "notifyCharacteristicChanged"

        // android.bluetooth.BluetoothStatusCodes (API 33+)
        const val ERROR_DEVICE_NOT_CONNECTED = 4
        const val ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION = 6
    }
}
