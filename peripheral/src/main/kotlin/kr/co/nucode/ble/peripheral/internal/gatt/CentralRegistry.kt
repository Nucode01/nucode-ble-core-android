package kr.co.nucode.ble.peripheral.internal.gatt

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.KnownCentral
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef

/**
 * central 목록과 central 별 상태(구독, MTU, 긴 쓰기 조각, onRead 캐시)의 소유자. 모듈 스레드에서만 불린다.
 * 목록에서 빠지면 그 central 의 상태를 모두 버린다.
 */
internal class CentralRegistry {
    private class Entry {
        var mtu: Int = DEFAULT_MTU
        val notify = LinkedHashSet<LocalCharacteristicRef>()
        val indicate = LinkedHashSet<LocalCharacteristicRef>()
        val prepared = LinkedHashMap<LocalCharacteristicRef, ByteArrayBuilder>()
        val readCache = HashMap<LocalCharacteristicRef, ByteArray>()
    }

    /** 긴 쓰기 조각. offset 이 이어져야 붙인다. */
    class ByteArrayBuilder {
        var bytes: ByteArray = ByteArray(0)
            private set

        fun append(offset: Int, value: ByteArray): Boolean {
            if (offset != bytes.size) return false
            bytes += value
            return true
        }
    }

    private val entries = LinkedHashMap<CentralId, Entry>()
    private val _centrals = MutableStateFlow<List<KnownCentral>>(emptyList())
    val centrals: StateFlow<List<KnownCentral>> = _centrals.asStateFlow()

    val ids: Set<CentralId> get() = entries.keys.toSet()

    fun contains(id: CentralId): Boolean = id in entries

    /** 새로 들어왔으면 true. */
    fun join(id: CentralId): Boolean {
        if (id in entries) return false
        entries[id] = Entry()
        publish()
        return true
    }

    fun leave(id: CentralId): Boolean {
        val removed = entries.remove(id) != null
        if (removed) publish()
        return removed
    }

    fun clear(): List<CentralId> {
        val left = entries.keys.toList()
        entries.clear()
        publish()
        return left
    }

    fun setMtu(id: CentralId, mtu: Int) {
        entries[id]?.mtu = mtu
        publish()
    }

    fun maxNotifyLength(id: CentralId): Int = (entries[id]?.mtu ?: DEFAULT_MTU) - ATT_HEADER

    /** CCCD 값: bit0 notify, bit1 indicate. */
    fun cccd(id: CentralId, ref: LocalCharacteristicRef): ByteArray {
        val entry = entries[id] ?: return byteArrayOf(0, 0)
        val bits = (if (ref in entry.notify) 1 else 0) or (if (ref in entry.indicate) 2 else 0)
        return byteArrayOf(bits.toByte(), 0)
    }

    /** 구독을 바꾸고, 구독 여부가 바뀌었으면 새 구독 여부를 돌려준다. 그대로면 null. */
    fun subscribe(id: CentralId, ref: LocalCharacteristicRef, notify: Boolean, indicate: Boolean): Boolean? {
        val entry = entries[id] ?: return null
        val before = ref in entry.notify || ref in entry.indicate
        if (notify) entry.notify += ref else entry.notify -= ref
        if (indicate) entry.indicate += ref else entry.indicate -= ref
        val after = notify || indicate
        publish()
        return if (before != after) after else null
    }

    fun isSubscribed(id: CentralId, ref: LocalCharacteristicRef): Boolean =
        entries[id]?.let { ref in it.notify || ref in it.indicate } == true

    /** notify 와 indicate 를 함께 켰으면 notify 로 보낸다. */
    fun usesIndicate(id: CentralId, ref: LocalCharacteristicRef): Boolean =
        entries[id]?.let { ref !in it.notify && ref in it.indicate } == true

    fun subscribers(ref: LocalCharacteristicRef): List<CentralId> = entries.filter { (_, e) -> ref in e.notify || ref in e.indicate }.keys.toList()

    /** 지운 서비스의 구독과 조각, 캐시를 버린다. */
    fun forget(refs: Collection<LocalCharacteristicRef>) {
        entries.values.forEach { e ->
            e.notify -= refs.toSet()
            e.indicate -= refs.toSet()
            refs.forEach { e.prepared.remove(it); e.readCache.remove(it) }
        }
        publish()
    }

    fun forgetAll() {
        entries.values.forEach { e ->
            e.notify.clear()
            e.indicate.clear()
            e.prepared.clear()
            e.readCache.clear()
        }
        publish()
    }

    /** 조각을 붙인다. offset 빈틈이나 512바이트 초과면 false 이고 그 characteristic 의 조각을 버린다. */
    fun appendPrepared(id: CentralId, ref: LocalCharacteristicRef, offset: Int, value: ByteArray, max: Int): PrepareResult {
        val entry = entries[id] ?: return PrepareResult.UnknownCentral
        val builder = entry.prepared.getOrPut(ref) { ByteArrayBuilder() }
        if (!builder.append(offset, value)) {
            entry.prepared.remove(ref)
            return PrepareResult.InvalidOffset
        }
        if (builder.bytes.size > max) {
            entry.prepared.remove(ref)
            return PrepareResult.TooLong
        }
        return PrepareResult.Appended
    }

    fun takePrepared(id: CentralId): Map<LocalCharacteristicRef, ByteArray> {
        val entry = entries[id] ?: return emptyMap()
        val taken = entry.prepared.mapValues { it.value.bytes }
        entry.prepared.clear()
        return taken
    }

    fun cachedRead(id: CentralId, ref: LocalCharacteristicRef): ByteArray? = entries[id]?.readCache?.get(ref)

    fun cacheRead(id: CentralId, ref: LocalCharacteristicRef, value: ByteArray) {
        entries[id]?.readCache?.set(ref, value)
    }

    private fun publish() {
        _centrals.value = entries.map { (id, e) ->
            KnownCentral(id, e.notify + e.indicate, e.mtu - ATT_HEADER)
        }
    }

    enum class PrepareResult { Appended, InvalidOffset, TooLong, UnknownCentral }

    companion object {
        const val DEFAULT_MTU = 23
        const val ATT_HEADER = 3
    }
}
