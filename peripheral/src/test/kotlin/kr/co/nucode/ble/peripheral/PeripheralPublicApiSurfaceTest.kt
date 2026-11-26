package kr.co.nucode.ble.peripheral

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 소스의 public 선언을 JVM 시그니처로 펼쳐 `api/ble-peripheral.api` 와 대조한다(core PublicApiSurfaceTest 와 같은 방식). */
class PeripheralPublicApiSurfaceTest {
    @Test
    fun `checked in API dump matches JVM signatures of Kotlin public declarations`() {
        val baseline = java.io.File("api/ble-peripheral.api")
        val actual = publicApiSignatures()
        if (System.getProperty("ble.api.dump") == "true") {
            baseline.writeText("# nucode BLE Peripheral Kotlin-public API (JVM member signatures)\n" + actual.joinToString("\n") + "\n")
        }
        assertTrue("public API baseline must be checked in at ${baseline.path}", baseline.isFile)
        val expected = baseline.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.sorted()
        assertEquals(expected.joinToString("\n"), actual.joinToString("\n"))
    }

    private fun publicApiSignatures(): List<String> {
        val sourceRoot = java.io.File("src/main/kotlin")
        val declaration = Regex(
            "^public (?:(?:data|sealed|value|fun) )?(?:class|interface|object|enum class) ([A-Za-z0-9_]+)",
            RegexOption.MULTILINE,
        )
        val topLevelMember = Regex("^public (?:(?:val|var) |fun (?!interface))", RegexOption.MULTILINE)
        val topLevelTypes = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val source = file.readText()
                val packageName = Regex("^package ([A-Za-z0-9_.]+)", RegexOption.MULTILINE)
                    .find(source)?.groupValues?.get(1).orEmpty()
                val types = declaration.findAll(source).map { match -> "$packageName.${match.groupValues[1]}" }
                val facade = "$packageName.${file.nameWithoutExtension}Kt".takeIf { topLevelMember.containsMatchIn(source) }
                types + listOfNotNull(facade)
            }
            .distinct()
            .toList()
        return buildList { topLevelTypes.forEach { addPublicSignatures(Class.forName(it)) } }.sorted()
    }

    private fun MutableList<String>.addPublicSignatures(type: Class<*>) {
        val typeFlags = buildList {
            add(Modifier.toString(type.modifiers))
            if (type.isSynthetic) add("synthetic")
        }.filter { it.isNotBlank() }.joinToString(" ")
        add(
            "TYPE $typeFlags ${type.name} extends=${type.genericSuperclass?.typeName ?: "-"} " +
                "implements=${type.genericInterfaces.joinToString(",") { it.typeName }}",
        )

        type.declaredConstructors
            .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
            .filterNot { it.isSynthetic }
            .forEach { constructor ->
                val flags = buildList {
                    add(Modifier.toString(constructor.modifiers))
                    if (constructor.isSynthetic) add("synthetic")
                }.filter { it.isNotBlank() }.joinToString(" ")
                add(
                    "CONSTRUCTOR $flags ${type.name}(" +
                        constructor.genericParameterTypes.joinToString(",") { it.typeName } +
                        ") throws=${constructor.genericExceptionTypes.joinToString(",") { it.typeName }}",
                )
            }
        type.declaredFields
            .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
            .filterNot { it.isSynthetic }
            .forEach { field ->
                val flags = buildList {
                    add(Modifier.toString(field.modifiers))
                    if (field.isSynthetic) add("synthetic")
                    if (field.isEnumConstant) add("enum")
                }.filter { it.isNotBlank() }.joinToString(" ")
                add("FIELD $flags ${field.genericType.typeName} ${type.name}.${field.name}")
            }
        type.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
            .filterNot { method ->
                method.isSynthetic ||
                    method.name in setOf("equals", "hashCode", "toString")
            }
            .forEach { method ->
                val flags = buildList {
                    add(Modifier.toString(method.modifiers))
                    if (method.isDefault) add("default")
                    if (method.isBridge) add("bridge")
                    if (method.isSynthetic) add("synthetic")
                }.filter { it.isNotBlank() }.joinToString(" ")
                val typeParameters = method.typeParameters.joinToString(",", prefix = "<", postfix = ">") { parameter ->
                    parameter.name + ":" + parameter.bounds.joinToString("&") { it.typeName }
                }
                add(
                    "METHOD $flags $typeParameters ${method.genericReturnType.typeName} ${type.name}.${method.name}(" +
                        method.genericParameterTypes.joinToString(",") { it.typeName } +
                        ") throws=${method.genericExceptionTypes.joinToString(",") { it.typeName }}",
                )
            }
        type.declaredClasses
            .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
            .forEach { nested -> addPublicSignatures(nested) }
    }
}
