plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "zMyBatis"

include(":core")
include(":mybatis-sandbox-agent")
include(":mybatis-engine")
