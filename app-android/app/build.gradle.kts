import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :app — Android 애플리케이션 + Compose. AGP 9 내장 Kotlin이라 kotlin-android는 미적용,
// Compose 컴파일러는 org.jetbrains.kotlin.plugin.compose(내장 Kotlin과 동일 버전)로 적용한다.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// release 서명 자격은 리포에 커밋하지 않는다. local.properties(gitignore) 또는 환경변수 경유로만 읽는다.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(key: String): String? = localProps.getProperty(key) ?: System.getenv(key)

android {
    namespace = "xyz.junproject.readlog"
    // compileSdk = 37: 최신 stable AndroidX(core-ktx 1.19.0·Compose BOM 2026.06.01)가 minCompileSdk 37 요구(AGP 9.2 max=37).
    // targetSdk 36 유지 — compileSdk 상향은 새 API 컴파일 허용일 뿐, 런타임 동작/기기 호환(minSdk 26) 불변.
    compileSdk = 37

    defaultConfig {
        applicationId = "xyz.junproject.readlog"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            // secrets/readlog-release.keystore — 경로/자격은 local.properties 경유(커밋 금지).
            val storeFilePath = secret("RELEASE_STORE_FILE")
            if (storeFilePath != null) {
                storeFile = file(storeFilePath)
                storePassword = secret("RELEASE_STORE_PASSWORD")
                keyAlias = secret("RELEASE_KEY_ALIAS")
                keyPassword = secret("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
            // network-security-config debug override(src/debug/res/xml)가 cleartext 허용(LAN 개발).
        }
        release {
            isMinifyEnabled = false
            // 자격이 주입된 경우에만 release 서명(자격 없이도 debug 빌드는 통과하도록).
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // Robolectric 스모크가 앱 리소스/매니페스트를 읽도록. stub Context 기본값 반환(헤드리스 Room 정합).
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Robolectric 유닛테스트는 호스트 JVM 이라 sqlite-bundled 의 android 변형(.so=안드로이드 ABI)을 로드할 수 없다.
// 유닛테스트 런타임 클래스패스에서만 -jvm 변형(호스트 네이티브 동봉)으로 치환한다(:data 테스트와 동일 전략).
// 앱 런타임(디바이스)은 android 변형 그대로다.
configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        resolutionStrategy.dependencySubstitution {
            substitute(module("androidx.sqlite:sqlite-bundled"))
                .using(module("androidx.sqlite:sqlite-bundled-jvm:${libs.versions.sqlite.get()}"))
        }
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":data"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    // 로컬 저장/전송 배선(수동 DI) — Room android 런타임 드라이버(BundledSQLiteDriver, p03 이월)·Retrofit.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.work.testing)
}
