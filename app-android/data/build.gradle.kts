import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :data — Android 라이브러리. Room(로컬 1차 저장소) + Retrofit/kotlinx.serialization 배선.
// AGP 9 내장 Kotlin이므로 kotlin-android 플러그인은 적용하지 않는다. KSP만 적용(Room 컴파일러, kapt 아님).
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

// Room schema export(C-6·C-18: release 마이그레이션 근거) — VCS 보관 디렉토리.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

android {
    namespace = "xyz.junproject.readlog.data"
    // compileSdk = 37: 리서치 pin(core-ktx 1.19.0·Compose BOM 2026.06.01 등 최신 stable)이 minCompileSdk 37을 요구.
    // AGP 9.2 최대 지원 API=37. minSdk 26(기기 호환)·targetSdk 36(런타임 동작)은 불변 — compileSdk는 컴파일 상한일 뿐.
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    buildTypes {
        debug {
            // 마이그레이션 정책: destructive fallback 은 debug flavor 에서만 허용(C-6·C-18).
            //   release 는 v1부터 migration 필수 + Room schema export VCS 보관.
            //   → DB(Room @Database)는 p03에서 도입하므로 지금은 배선 주석만 남긴다.
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // 헤드리스 Room 테스트(BundledSQLiteDriver)에서 stub Context(ContextWrapper(null))의 미오버라이드
        // android.jar 호출이 "Stub!" 예외 대신 기본값을 반환하도록. 실 DB 구동은 드라이버 경로라 영향 없음.
        unitTests.isReturnDefaultValues = true
    }

    // 공유 계약 fixture(C-4) — 서버 sync 테스트 리소스를 :data 테스트 classpath 로 링크(단일 출처).
    //   classpath 에서 `/sync-fixtures/<name>` 로 접근된다(Fixtures.kt D1). server/src/test/resources 는
    //   sync-fixtures 만 담고 있어 다른 리소스 오염 없음.
    sourceSets {
        getByName("test") {
            resources.srcDir("$rootDir/../server/src/test/resources")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(libs.androidx.core.ktx)

    // Room — 미러 4엔티티 + outbox(+revision)를 한 트랜잭션으로 쓰는 스키마/DAO/Repository.
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    // BundledSQLiteDriver 는 :data main 이 참조하지 않는다(드라이버 런타임 배선은 p04 :app).
    // JVM 유닛테스트만 호스트 네이티브가 필요하므로 아래 test 전용으로 -jvm 변형을 넣는다(android 변형과 클래스 충돌 회피).

    // 네트워크 — Retrofit + kotlinx.serialization(계약 fixture 소비)은 p03에서 배선.
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Room JVM(호스트) 테스트용 BundledSQLiteDriver — 데스크톱 네이티브 포함(-jvm 변형).
    testImplementation(libs.androidx.sqlite.bundled.jvm)
    // Room 왕복 테스트 하네스 — MockWebServer(레거시 okhttp3.mockwebserver API, okhttp 5 정합).
    testImplementation(libs.okhttp.mockwebserver)
}
