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

// Only the isolated JVM modules may fork. IDE fixtures share platform state.
tasks.test {
    if (providers.gradleProperty("fastCi").orNull == "true") {
        maxParallelForks = 2
    }
}
