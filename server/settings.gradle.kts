plugins {
    // JDK 21 toolchain auto-provisioning (foojay) — 시스템 java 버전과 무관하게 빌드 JDK 확보
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "readlog"
