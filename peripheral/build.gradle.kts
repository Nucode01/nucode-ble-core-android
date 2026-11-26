plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

// core 와 같은 버전·태그로 낸다(요청서 D5).
val sdkGroupId = "kr.co.nucode"
val sdkArtifactId = "ble-peripheral"
val sdkVersion = "0.8.0"

kotlin {
    explicitApi()
}

val bleContractDirProperty = providers.gradleProperty("bleContractDir")
val bleContractDir: File = bleContractDirProperty.map { rootProject.file(it) }.getOrElse(rootProject.file("../contract"))

android {
    namespace = "kr.co.nucode.ble.peripheral"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }

    sourceSets["main"].java.srcDirs("src/main/kotlin")
    sourceSets["test"].java.srcDirs("src/test/kotlin")

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // 공개 API 가 core 의 BleUuid · BleFailure · AdapterState 와 코루틴 Flow 를 노출한다.
    api(project(":core"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = sdkGroupId
            artifactId = sdkArtifactId
            version = sdkVersion

            afterEvaluate { from(components["release"]) }

            pom {
                name.set("nucode BLE Peripheral")
                description.set("폰의 광고와 GATT 서버(peripheral 역할). Kotlin 구현")
            }
        }
    }
    repositories {
        mavenLocal()
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("ble.contract.dir", bleContractDir.absolutePath)
    systemProperty("ble.contract.required", bleContractDirProperty.isPresent.toString())
    // -PbleApiDump=true 로 돌리면 api/ble-peripheral.api 를 지금 선언으로 다시 쓴다.
    systemProperty("ble.api.dump", providers.gradleProperty("bleApiDump").getOrElse("false"))
    if (bleContractDir.isDirectory) {
        inputs.dir(bleContractDir).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("bleContract")
    }
}
