plugins {
    alias(libs.plugins.kotlin)
}

kotlin {
    jvmToolchain(JavaVersion.current().majorVersion.toInt())
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(kotlin("stdlib"))
    testImplementation(libs.junit)
}
