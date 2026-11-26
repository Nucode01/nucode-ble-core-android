package kr.co.nucode.ble.peripheral.contract

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 시나리오 하나의 레인별 기록. 기록 원천이 여러 코루틴이라 잠금으로 모은다. */
internal class RoleLog {
    private val lock = Any()
    private val lanes = RoleLanes.ALL.associateWith { mutableListOf<String>() }
    private val lastValues = RoleLanes.ALL.associateWith { MutableStateFlow<String?>(null) }
    private val counts = RoleLanes.ALL.associateWith { MutableStateFlow(0) }
    private var closed = false

    fun last(lane: String): StateFlow<String?> = lastValues.getValue(lane)

    fun count(lane: String): StateFlow<Int> = counts.getValue(lane)

    fun add(lane: String, entry: String) = synchronized(lock) {
        if (closed) return@synchronized
        val list = lanes.getValue(lane)
        if (lane in RoleLanes.VALUE && list.lastOrNull() == entry) return@synchronized
        list += entry
        lastValues.getValue(lane).value = entry
        counts.getValue(lane).value = list.size
    }

    /** 이후 기록을 버린다. 정리 단계(central 끊기, close)는 판정에 들어가지 않는다. */
    fun close() = synchronized(lock) { closed = true }

    fun snapshot(): Map<String, List<String>> = synchronized(lock) { lanes.mapValues { it.value.toList() } }
}

internal class RoleReport(
    val scenario: RoleScenario,
    val platform: String,
    val lanes: Map<String, List<String>>,
    val failure: String?,
) {
    val passed: Boolean get() = failure == null

    /** 상위 README §실행 대상과 러너의 줄 형식. 여섯 레인을 모두 낸다(peripheral-role README §기록의 순서). */
    fun lines(): List<String> {
        val prefix = "CONTRACT|$platform|${scenario.id}|"
        val body = RoleLanes.ALL.flatMap { lane -> lanes[lane].orEmpty().map { "$prefix$lane|$it" } }
        val verdict = if (failure == null) "${prefix}verdict|PASS" else "${prefix}verdict|FAIL|${failure.replace('\n', ' ')}"
        return body + verdict
    }

    override fun toString(): String = lines().joinToString("\n")
}
