package kr.co.nucode.ble.peripheral.contract

import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.contract.ContractFormatException

/**
 * peripheral 역할 계약의 읽기 규칙(contract/peripheral-role/README.md). root 의 기준 구현 `tools/check_peripheral_role.py` 와
 * 규칙 하나하나가 같다. 두 구현은 `format-tests/load-cases.json` 의 같은 사례로 시험한다.
 * 검사 함수는 오류 목록을 돌려주고, `read*` 는 오류가 없을 때만 값을 만든다.
 */
internal class RoleReader(private val failureCodes: Set<String>) {

    fun readGatt(doc: Any?, fileName: String): RoleGatt {
        val errs = checkGatt(doc, fileName)
        if (errs.isNotEmpty()) throw ContractFormatException(errs.joinToString("; "))
        doc as Map<*, *>
        val services = (doc["services"] as Map<*, *>).entries.associate { (sym, svc) ->
            svc as Map<*, *>
            sym as String to RoleServiceDef(bleUuid(svc["uuid"] as String), svc["advertiseOnly"] == true)
        }
        val chars = (doc["characteristics"] as? Map<*, *>).orEmpty().entries.associate { (sym, ch) ->
            ch as Map<*, *>
            sym as String to RoleCharacteristicDef(
                service = ch["service"] as String,
                uuid = bleUuid(ch["uuid"] as String),
                properties = (ch["properties"] as List<*>).map { PROPERTIES.getValue(it as String) }.toSet(),
                value = hexBytes(ch["value"] as? String ?: ""),
            )
        }
        return RoleGatt(fileName, services, chars)
    }

    fun readScenario(doc: Any?, fileId: String, gatts: Map<String, RoleGatt>): RoleScenario {
        val errs = checkScenario(doc, fileId, gatts)
        if (errs.isNotEmpty()) throw ContractFormatException(errs.joinToString("; "))
        doc as Map<*, *>
        return RoleScenario(
            id = doc["id"] as String,
            summary = doc["summary"] as String,
            runsOn = (doc["runsOn"] as List<*>).map { it as String },
            platforms = (doc["platforms"] as? List<*>)?.map { it as String } ?: ALL_PLATFORMS,
            gatt = gatts.getValue(doc["gatt"] as String),
            steps = (doc["steps"] as List<*>).map { step(it as Map<*, *>) },
            expect = (doc["expect"] as Map<*, *>).entries.associate { (lane, lines) -> lane as String to (lines as List<*>).map { it as String } },
        )
    }

    /** 시나리오 단계 하나. 중계 `perform` 의 `step` 도 이것으로 읽는다(보낸 쪽이 이미 검사했다). */
    fun step(s: Map<*, *>): RoleStep {
        val timeout = (s["timeoutMs"] as Long?)
        s["await"]?.let { lane ->
            val ms = timeout ?: AWAIT_TIMEOUT_MS
            return if ("is" in s) RoleStep.AwaitIs(lane as String, s["is"] as String, ms) else RoleStep.AwaitCount(lane as String, (s["count"] as Long).toInt(), ms)
        }
        val value = (s["hex"] as String?)?.let(::hexBytes) ?: (s["pattern"] as Long?)?.let { patternBytes(it.toInt()) }
        s["call"]?.let { name ->
            return RoleStep.Call(
                name = name as String,
                service = s["service"] as String?,
                services = (s["services"] as List<*>?)?.map { it as String }.orEmpty(),
                char = s["char"] as String?,
                value = value,
            )
        }
        return RoleStep.Central(
            name = s["central"] as String,
            service = s["service"] as String?,
            char = s["char"] as String?,
            value = value,
            withResponse = s["mode"] != "withoutResponse",
            timeoutMs = timeout ?: SCAN_TIMEOUT_MS,
        )
    }

    /** 서비스 정의 하나 → 오류 목록. */
    fun checkGatt(doc: Any?, name: String): List<String> {
        if (doc !is Map<*, *>) return listOf("객체가 아니다")
        val errs = mutableListOf<String>()
        unknownKeys(doc, GATT_KEYS)?.let { errs += "모르는 키 $it" }
        if (!isOne(doc["format"])) errs += "format 이 1 이 아니다"
        if (doc["name"] != name) errs += "name 이 파일 이름 '$name' 과 다르다"
        val services = doc["services"]
        if (services !is Map<*, *> || services.isEmpty()) return errs + "services 가 비었거나 객체가 아니다"
        val seenUuids = mutableSetOf<Any?>()
        for ((sym, svc) in services) {
            if (sym !is String || !SYMBOL.matches(sym)) errs += "서비스 기호 '$sym' 모양이 틀렸다"
            if (svc !is Map<*, *>) {
                errs += "서비스 $sym 가 객체가 아니다"
                continue
            }
            unknownKeys(svc, SERVICE_KEYS)?.let { errs += "서비스 $sym: 모르는 키 $it" }
            val uuid = svc["uuid"]
            if (uuid !is String || !UUID_TEXT.matches(uuid)) {
                errs += "서비스 $sym: uuid 가 소문자 128비트 UUID 가 아니다"
            } else if (uuid in seenUuids) {
                errs += "서비스 $sym: uuid 가 겹친다"
            }
            seenUuids += uuid
            if ("advertiseOnly" in svc && svc["advertiseOnly"] != true) errs += "서비스 $sym: advertiseOnly 는 true 만 쓴다"
        }
        val chars = if ("characteristics" in doc) doc["characteristics"] else emptyMap<String, Any>()
        if (chars !is Map<*, *>) return errs + "characteristics 가 객체가 아니다"
        val charUuids = mutableSetOf<Pair<Any?, Any?>>()
        for ((sym, ch) in chars) {
            val m = (sym as? String)?.let(CHAR_SYMBOL::matchEntire)
            if (m == null) errs += "characteristic 기호 '$sym' 모양이 틀렸다"
            if (ch !is Map<*, *>) {
                errs += "characteristic $sym 가 객체가 아니다"
                continue
            }
            unknownKeys(ch, CHAR_KEYS)?.let { errs += "characteristic $sym: 모르는 키 $it" }
            val svc = ch["service"]
            if (svc !in services.keys) {
                errs += "characteristic $sym: 서비스 '$svc' 가 없다"
            } else if ((services[svc] as? Map<*, *>)?.get("advertiseOnly") == true) {
                errs += "characteristic $sym: advertiseOnly 서비스에 둘 수 없다"
            }
            if (m != null && m.groupValues[1] != svc) errs += "characteristic $sym: 기호 앞부분이 service '$svc' 와 다르다"
            val uuid = ch["uuid"]
            if (uuid !is String || !UUID_TEXT.matches(uuid)) {
                errs += "characteristic $sym: uuid 가 소문자 128비트 UUID 가 아니다"
            } else if ((svc to uuid) in charUuids) {
                errs += "characteristic $sym: 같은 서비스 안에서 uuid 가 겹친다"
            }
            charUuids += svc to uuid
            val props = ch["properties"]
            if (props !is List<*> || props.isEmpty()) {
                errs += "characteristic $sym: properties 가 비었다"
            } else {
                val bad = props.filter { it !in PROPERTIES.keys }
                if (bad.isNotEmpty()) errs += "characteristic $sym: 모르는 properties $bad"
                if (props.map { it.toString() }.toSet().size != props.size) errs += "characteristic $sym: properties 가 겹친다"
            }
            if ("value" in ch) {
                val v = ch["value"]
                if (v !is String || !HEX.matches(v)) {
                    errs += "characteristic $sym: value 가 대문자 16진수가 아니다"
                } else if (v.length / 2 > MAX_VALUE) {
                    errs += "characteristic $sym: value 가 512바이트를 넘는다"
                }
            }
        }
        return errs
    }

    /** 시나리오 하나 → 오류 목록. [gatts] 는 검사를 통과한 서비스 정의다. */
    fun checkScenario(doc: Any?, fileId: String, gatts: Map<String, RoleGatt>): List<String> {
        if (doc !is Map<*, *>) return listOf("객체가 아니다")
        val errs = mutableListOf<String>()
        unknownKeys(doc, SCENARIO_KEYS)?.let { errs += "모르는 키 $it" }
        val missing = SCENARIO_REQUIRED.filter { it !in doc }
        if (missing.isNotEmpty()) return errs + "필수 키가 없다 ${missing.sorted()}"
        if (!isOne(doc["format"])) errs += "format 이 1 이 아니다"
        if (doc["id"] != fileId) errs += "id 가 파일 이름 '$fileId' 과 다르다"
        if (doc["status"] !in setOf("draft", "frozen")) errs += "status 는 draft · frozen 중 하나다"
        if (!isDistinctSubset(doc["runsOn"], setOf("sim", "device"))) errs += "runsOn 은 sim · device 중 하나 이상이다"
        var platforms: List<*> = ALL_PLATFORMS
        if ("platforms" in doc) {
            if (isDistinctSubset(doc["platforms"], ALL_PLATFORMS.toSet())) {
                platforms = doc["platforms"] as List<*>
            } else {
                errs += "platforms 는 android · ios 중 하나 이상이다"
            }
        }
        val gatt = (doc["gatt"] as? String)?.let(gatts::get) ?: return errs + "gatt '${doc["gatt"]}' 가 없다"

        val steps = doc["steps"]
        if (steps !is List<*> || steps.isEmpty()) return errs + "steps 가 비었다"
        var scanned = false
        for ((i, step) in steps.withIndex()) {
            val where = "steps[$i]"
            if (step !is Map<*, *>) {
                errs += "$where: 객체가 아니다"
                continue
            }
            val kinds = listOf("call", "central", "await").filter { it in step }
            if (kinds.size != 1) {
                errs += "$where: call · central · await 중 정확히 하나를 준다"
                continue
            }
            val kind = kinds.single()
            if (kind == "await") {
                errs += checkAwait(step, where)
                continue
            }
            val name = step[kind]
            val table = if (kind == "call") CALLS else CENTRALS
            val keys = table[name]
            if (keys == null) {
                errs += "$where: 모르는 $kind '$name'"
                continue
            }
            unknownKeys(step, keys + kind)?.let { errs += "$where: $name 에 모르는 키 $it" }
            if ("service" in keys) {
                val sym = step["service"]
                val svc = gatt.services[sym]
                if (svc == null) {
                    errs += "$where: 서비스 기호 '$sym' 가 없다"
                } else if (name in setOf("addService", "removeService") && svc.advertiseOnly) {
                    errs += "$where: advertiseOnly 서비스 $sym 는 $name 에 쓸 수 없다"
                }
            }
            if (name == "startAdvertising" && "services" in step) {
                val list = step["services"]
                if (list !is List<*> || list.map { it.toString() }.toSet().size != list.size) {
                    errs += "$where: services 는 겹치지 않는 서비스 기호 목록이다"
                } else {
                    errs += list.filter { it !in gatt.services.keys }.map { "$where: 서비스 기호 '$it' 가 없다" }
                }
            }
            if ("char" in keys && step["char"] !in gatt.characteristics.keys) errs += "$where: characteristic 기호 '${step["char"]}' 가 없다"
            if ("hex" in keys) errs += checkPayload(step, where)
            if ("mode" in step && step["mode"] !in setOf("withResponse", "withoutResponse")) {
                errs += "$where: mode 는 withResponse · withoutResponse 중 하나다"
            }
            if ("timeoutMs" in step) errs += checkTimeout(step["timeoutMs"], where)
            if (kind == "central" && name == "scan") scanned = true
            if (kind == "central" && name == "connect" && !scanned) errs += "$where: connect 앞에 central scan 이 없다"
        }

        val expect = doc["expect"]
        if (expect !is Map<*, *>) return errs + "expect 가 객체가 아니다"
        for ((lane, lines) in expect) {
            if (lane !in RoleLanes.ALL) {
                errs += "expect: 모르는 레인 '$lane'"
                continue
            }
            if (lines !is List<*> || lines.any { it !is String }) {
                errs += "expect.$lane: 문자열 목록이 아니다"
                continue
            }
            for (line in lines) {
                FAIL_CODE.findAll(line as String).map { it.groupValues[1] }.filter { it !in failureCodes }
                    .forEach { errs += "expect.$lane: 모르는 실패 코드 $it" }
            }
        }
        if (RoleLanes.CENTRALS in expect && platforms.size != 1) errs += "expect.centrals 는 platforms 가 하나인 시나리오에만 둔다"

        val ignore = if ("diffIgnore" in doc) doc["diffIgnore"] else emptyList<Any>()
        if (ignore !is List<*>) {
            errs += "diffIgnore 가 목록이 아니다"
        } else {
            for (item in ignore) {
                if (item !is String || '|' !in item || item.substringBefore('|') !in RoleLanes.ALL) {
                    errs += "diffIgnore: '$item' 는 '<레인>|<패턴>' 모양이 아니다"
                }
            }
        }
        return errs
    }

    private fun checkAwait(step: Map<*, *>, where: String): List<String> {
        val errs = mutableListOf<String>()
        val lane = step["await"]
        unknownKeys(step, setOf("await", "is", "count", "timeoutMs"))?.let { errs += "$where: await 에 모르는 키 $it" }
        val has = listOf("is", "count").filter { it in step }
        if (has.size != 1) return errs + "$where: is 와 count 중 정확히 하나를 준다"
        if ("is" in step) {
            if (lane !in RoleLanes.AWAIT_IS) errs += "$where: '$lane' 레인은 is 로 기다릴 수 없다"
            if (step["is"] !is String) errs += "$where: is 가 문자열이 아니다"
        } else {
            if (lane !in RoleLanes.AWAIT_COUNT) errs += "$where: '$lane' 레인은 count 로 기다릴 수 없다"
            val c = step["count"]
            if (c !is Long || c < 1) errs += "$where: count 는 1 이상의 정수다"
        }
        if ("timeoutMs" in step) errs += checkTimeout(step["timeoutMs"], where)
        return errs
    }

    private fun checkPayload(step: Map<*, *>, where: String): List<String> {
        val has = listOf("hex", "pattern").filter { it in step }
        if (has.size != 1) return listOf("$where: hex 와 pattern 중 정확히 하나를 준다")
        if ("hex" in step) {
            val v = step["hex"]
            return if (v !is String || !HEX.matches(v)) listOf("$where: hex 가 대문자 16진수가 아니다") else emptyList()
        }
        val n = step["pattern"]
        return if (n !is Long || n < 256 || n > 65536 || n % 256 != 0L) listOf("$where: pattern 은 256의 배수(256~65536)다") else emptyList()
    }

    private fun checkTimeout(v: Any?, where: String): List<String> =
        if (v !is Long || v < 1) listOf("$where: timeoutMs 는 1 이상의 정수다") else emptyList()

    /** 목록이고, 비어 있지 않고, 모두 [allowed] 안에 있고, 겹치지 않는다. */
    private fun isDistinctSubset(v: Any?, allowed: Set<String>): Boolean =
        v is List<*> && v.isNotEmpty() && v.all { it in allowed } && v.toSet().size == v.size

    private fun unknownKeys(map: Map<*, *>, allowed: Set<String>): List<String>? =
        map.keys.map { it.toString() }.filter { it !in allowed }.sorted().takeIf { it.isNotEmpty() }

    /** 기준 구현(Python)의 `!= 1` 과 같게 1 과 1.0 을 받아들인다. */
    private fun isOne(v: Any?): Boolean = v is Number && v.toDouble() == 1.0

    companion object {
        const val SCAN_TIMEOUT_MS = 10_000L
        const val AWAIT_TIMEOUT_MS = 15_000L
        private const val MAX_VALUE = 512

        val ALL_PLATFORMS = listOf("android", "ios")
        private val SYMBOL = Regex("^[a-z][a-z0-9]*$")
        private val CHAR_SYMBOL = Regex("^([a-z][a-z0-9]*)\\.([a-z][a-z0-9]*)$")
        private val UUID_TEXT = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val HEX = Regex("^(?:[0-9A-F]{2})*$")
        private val FAIL_CODE = Regex("(?:\\bfail |\\(Failed:)([A-Z][A-Z0-9_]*)")

        /** 서비스 정의의 properties 어휘 → 공개 API. 공개 API 의 WriteWithResponse 는 `write` 다. */
        val PROPERTIES = mapOf(
            "read" to CharacteristicProperty.Read,
            "write" to CharacteristicProperty.WriteWithResponse,
            "writeWithoutResponse" to CharacteristicProperty.WriteWithoutResponse,
            "notify" to CharacteristicProperty.Notify,
            "indicate" to CharacteristicProperty.Indicate,
        )

        private val GATT_KEYS = setOf("format", "name", "summary", "services", "characteristics")
        private val SERVICE_KEYS = setOf("uuid", "advertiseOnly")
        private val CHAR_KEYS = setOf("service", "uuid", "properties", "value")
        private val SCENARIO_KEYS = setOf("format", "id", "summary", "status", "runsOn", "platforms", "gatt", "steps", "expect", "diffIgnore")
        private val SCENARIO_REQUIRED = listOf("format", "id", "summary", "status", "runsOn", "gatt", "steps", "expect")

        private val CALLS = mapOf(
            "startAdvertising" to setOf("services"),
            "stopAdvertising" to emptySet(),
            "addService" to setOf("service"),
            "removeService" to setOf("service"),
            "removeAllServices" to emptySet(),
            "setValue" to setOf("char", "hex", "pattern"),
            "notify" to setOf("char", "hex", "pattern"),
            "close" to emptySet(),
        )
        private val CENTRALS = mapOf(
            "scan" to setOf("service", "timeoutMs"),
            "connect" to emptySet(),
            "disconnect" to emptySet(),
            "read" to setOf("char"),
            "write" to setOf("char", "hex", "pattern", "mode"),
            "subscribe" to setOf("char"),
            "unsubscribe" to setOf("char"),
        )
    }
}
