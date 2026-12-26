import org.gradle.jvm.toolchain.JavaLanguageVersion

plugins {
    `java-library`
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(JavaVersion.current().majorVersion.toInt()))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly(libs.mybatis)

    testImplementation(libs.mybatis)
    testImplementation(libs.junit)
}
