import org.gradle.api.tasks.testing.Test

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
    implementation(project(":core"))
    implementation(libs.mybatis)
    implementation(kotlin("stdlib"))
    runtimeOnly(project(":mybatis-sandbox-agent"))

    testImplementation(libs.junit)
}

tasks.named("check") {
    dependsOn(":mybatis-sandbox-agent:check")
}


tasks.withType<Test>().configureEach {
    addTestOutputListener { _, event ->
        event.message
            .lineSequence()
            .filter { it.startsWith("ZMYBATIS_PREPARATION_SCALE ") }
            .forEach { logger.lifecycle(it) }
    }
}

// Only the isolated JVM modules may fork. IDE fixtures share platform state.
tasks.test {
    if (providers.gradleProperty("fastCi").orNull == "true") {
        maxParallelForks = 2
    }
}
