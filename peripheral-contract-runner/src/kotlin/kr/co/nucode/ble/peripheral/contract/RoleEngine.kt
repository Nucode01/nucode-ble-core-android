package kr.co.nucode.ble.peripheral.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.contract.ContractMatch
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.PeripheralEvent

/**
 * peripheral 역할 시나리오 하나를 돌린다(contract/peripheral-role/README.md §단계 · §기록). 공개 API 만 쓰므로 sim 과 device 가 같이 쓴다.
 *
 * 순서: 기록기 구독 → 단계 → 마지막 기록이 들어올 시간([SETTLE_MILLIS]) → 기록 닫기 → 상대 central 정리([RoleCentral.finish]) · peripheral close → 대조.
 * 기록을 닫은 뒤에 정리해야 정리가 남기는 `Idle` · `{}` 가 판정에 들어가지 않는다.
 */
internal class RoleEngine(private val target: RoleTarget) {

    suspend fun run(scenario: RoleScenario): RoleReport = coroutineScope {
        val log = RoleLog()
        val gatt = scenario.gatt
        val central = target.central
        central.onNotification = { ref -> log.add(RoleLanes.CENTRAL, "notify ${gatt.charSymbol(ref)}") }
        val recorders = startRecorders(log, gatt)

        var failure: String? = null
        try {
            for ((index, step) in scenario.steps.withIndex()) {
                failure = try {
                    execute(step, gatt, log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "러너 오류 ${e::class.java.simpleName}: ${e.message}"
                }?.let { "steps[$index] $it" }
                if (failure != null) break
            }
            if (failure == null) delay(SETTLE_MILLIS)
        } finally {
            log.close()
            recorders.forEach { it.cancel() }
            central.onNotification = null
            // 취소돼도 정리한다. 상대 central 을 끊지 않고 peripheral 을 닫지 않으면 다음 시나리오가 그 위에서 시작한다.
            withContext(NonCancellable) {
                try {
                    central.finish()
                } catch (_: Exception) {
                    // 정리 단계의 실패(중계 끊김 포함)는 판정에 넣지 않는다. 중계가 끊겼으면 러너가 실행을 멈춘다.
                } finally {
                    target.peripheral.close()
                }
            }
        }

        val lanes = log.snapshot()
        RoleReport(scenario, target.platform, lanes, failure ?: mismatch(scenario.expect, lanes))
    }

    /**
     * 첫 단계 전에 구독한다. 사건 흐름은 다시 보내 주지 않고 값 흐름은 중간 값을 합치므로,
     * 값이 바뀌는 자리에서 바로 기록하려고 Unconfined 로 받는다.
     */
    private fun CoroutineScope.startRecorders(log: RoleLog, gatt: RoleGatt) = target.peripheral.let { p ->
        listOf(
            launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                p.advertisingState.collect { log.add(RoleLanes.ADVERTISING, render(it)) }
            },
            launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                p.services.collect { list -> log.add(RoleLanes.SERVICES, list.map { gatt.serviceSymbol(it.uuid) }.sorted().joinToString(",", "{", "}")) }
            },
            launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                p.centrals.collect { log.add(RoleLanes.CENTRALS, it.size.toString()) }
            },
            launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                p.events.collect { event -> render(event, gatt)?.let { log.add(RoleLanes.EVENTS, it) } }
            },
        )
    }

    /** 단계 하나. 단계 실패(기다림 시간 초과)면 이유를, 아니면 null 을 돌려준다. */
    private suspend fun execute(step: RoleStep, gatt: RoleGatt, log: RoleLog): String? {
        when (step) {
            is RoleStep.Call -> log.add(RoleLanes.RESULT, call(step, gatt))
            is RoleStep.Central -> log.add(RoleLanes.CENTRAL, central(step, gatt))
            is RoleStep.AwaitIs -> {
                val seen = withTimeoutOrNull(step.timeoutMs) {
                    log.last(step.lane).first { it != null && ContractMatch.entry(step.pattern, it) }
                }
                if (seen == null) return "await ${step.lane} is '${step.pattern}' 시간 초과(마지막 ${log.last(step.lane).value})"
            }
            is RoleStep.AwaitCount -> {
                val seen = withTimeoutOrNull(step.timeoutMs) { log.count(step.lane).first { it >= step.count } }
                if (seen == null) return "await ${step.lane} count ${step.count} 시간 초과(${log.count(step.lane).value}개)"
            }
        }
        return null
    }

    /** 폰 호출 하나 → `result` 레인 한 줄. 공개 실패 코드는 단계 실패가 아니라 결과 줄이다. */
    private suspend fun call(step: RoleStep.Call, gatt: RoleGatt): String {
        val p = target.peripheral
        val head = listOfNotNull(step.name, step.service, step.char).joinToString(" ")
        return try {
            when (step.name) {
                "startAdvertising" -> p.startAdvertising(AdvertiseRequest(serviceUuids = step.services.map { gatt.services.getValue(it).uuid }))
                "stopAdvertising" -> p.stopAdvertising()
                "addService" -> p.addService(gatt.localService(step.service!!))
                "removeService" -> p.removeService(gatt.services.getValue(step.service!!).uuid)
                "removeAllServices" -> p.removeAllServices()
                "setValue" -> p.setValue(gatt.ref(step.char!!), step.value!!)
                "notify" -> {
                    val result = p.notify(gatt.ref(step.char!!), step.value!!)
                    val failed = result.failed.values.map { it.code.value }.sorted().joinToString(",", "{", "}")
                    return "$head ok ${result.sentTo.size} $failed"
                }
                "close" -> p.close()
                else -> error("모르는 호출 ${step.name}")
            }
            "$head ok"
        } catch (e: BleException) {
            "$head fail ${e.failure.code.value}"
        }
    }

    /** 상대 central 동작 하나 → `central` 레인 한 줄. */
    private suspend fun central(step: RoleStep.Central, gatt: RoleGatt): String {
        val c = target.central
        if (step.name == "scan") {
            return if (c.scan(gatt.services.getValue(step.service!!).uuid, step.timeoutMs)) "scan ok" else "scan none"
        }
        val head = listOfNotNull(step.name, step.char).joinToString(" ")
        return try {
            when (step.name) {
                "connect" -> c.connect()
                "disconnect" -> c.disconnect()
                "read" -> return "$head ok" + c.read(gatt.ref(step.char!!)).toHex().let { if (it.isEmpty()) "" else " $it" }
                "write" -> c.write(gatt.ref(step.char!!), step.value!!, step.withResponse)
                "subscribe" -> c.subscribe(gatt.ref(step.char!!))
                "unsubscribe" -> c.unsubscribe(gatt.ref(step.char!!))
                else -> error("모르는 central 동작 ${step.name}")
            }
            "$head ok"
        } catch (e: RoleCentralFailure) {
            "$head fail ${e.code}"
        }
    }

    private fun mismatch(expect: Map<String, List<String>>, lanes: Map<String, List<String>>): String? =
        RoleLanes.ALL.filter { it in expect }
            .filterNot { ContractMatch.matches(expect.getValue(it), lanes[it].orEmpty()) }
            .joinToString("; ") { "$it 기대 ${expect[it]} 실제 ${lanes[it]}" }
            .ifEmpty { null }

    companion object {
        /** 마지막 단계 뒤 기록이 들어올 시간. */
        const val SETTLE_MILLIS = 500L

        fun render(state: AdvertisingState): String = when (state) {
            is AdvertisingState.Advertising -> "Advertising"
            is AdvertisingState.Idle -> state.lastFailure?.let { "Idle(Failed:${it.code.value})" } ?: "Idle"
        }

        /** README §기록 `events`. 연결 사건과 재등록 실패는 남기지 않는다(null). */
        fun render(event: PeripheralEvent, gatt: RoleGatt): String? = when (event) {
            is PeripheralEvent.Write -> "Write ${gatt.charSymbol(event.characteristic)} ${event.value.size}"
            is PeripheralEvent.Read -> "Read ${gatt.charSymbol(event.characteristic)}"
            is PeripheralEvent.Subscribed -> "Subscribed ${gatt.charSymbol(event.characteristic)}"
            is PeripheralEvent.Unsubscribed -> "Unsubscribed ${gatt.charSymbol(event.characteristic)}"
            is PeripheralEvent.ErrorResponded ->
                "ErrorResponded ${event.characteristic?.let(gatt::charSymbol) ?: event.descriptor} ${"%02X".format(event.status)}"
            is PeripheralEvent.Connected, is PeripheralEvent.Disconnected, is PeripheralEvent.ServiceRestoreFailed -> null
        }
    }
}
