// 루트 빌드 스크립트 — 플러그인은 여기서 alias만 선언(apply false), 실제 적용은 각 모듈에서.
// AGP 9는 내장 Kotlin(built-in)이라 android 모듈에는 kotlin-android 플러그인을 적용하지 않는다.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}
