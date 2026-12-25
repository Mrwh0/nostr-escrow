import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
    application
}

kotlin { jvmToolchain(21) }
application { mainClass.set("com.localpleb.server.ApplicationKt") }

val lepVersion = "0.1.0-regtest.24"
val lepHash = "c71ae7fa72ddcacc9507e6889e555734662f64d047b14fce82f223e0c0bda013"

dependencies {
    implementation("org.localpleb:lep-protocol-jvm:$lepVersion")
    implementation("io.ktor:ktor-server-cio:3.6.3")
    implementation("io.ktor:ktor-server-websockets:3.6.3")
    implementation("io.ktor:ktor-client-cio:3.6.3")
    implementation("fr.acinq.bitcoin:bitcoin-kmp:0.34.1")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-client-websockets:3.6.3")
    testImplementation("io.ktor:ktor-server-test-host:3.6.3")
    testImplementation("com.google.zxing:core:3.5.4")
}

// Maven Local permits replacing a version. Verify the actual binary used for compilation and packaging.
val verifyLep = tasks.register("verifyLep") {
    group = "verification"
    val expected = lepHash
    val fileName = "lep-protocol-jvm-$lepVersion.jar"
    val jars = configurations.runtimeClasspath.get().filter { it.name.startsWith("lep-protocol-jvm-") }
    inputs.files(jars)
    doLast {
        val jar = jars.singleFile
        val hash = MessageDigest.getInstance("SHA-256").digest(jar.readBytes())
        check(jar.name == fileName && hash.joinToString("") { "%02x".format(it) } == expected) {
            "Unexpected LEP binary. Rebuild the pinned release before using the mediator."
        }
    }
}
tasks.named("compileKotlin") { dependsOn(verifyLep) }

tasks.processResources { from("scripts/merge_orders.sql") }
tasks.test {
    val browserClient = providers.environmentVariable("LOCALPLEB_WASM_CLIENT").orElse("")
    val buyer = providers.environmentVariable("LOCALPLEB_ANDROID_BUYER").orElse("")
    inputs.property("androidBuyer", buyer)
    useJUnit {
        if (buyer.get().isBlank()) excludeCategories("com.localpleb.server.PhysicalBuyer")
    }
    inputs.property("wasmClient", browserClient)
    outputs.upToDateWhen { browserClient.get().isEmpty() }
    systemProperty("localpleb.testClasspath", classpath.asPath)
    for (name in listOf("LOCALPLEB_PG_TEST", "LOCALPLEB_CORE_TEST", "BITCOIN_BIN", "NAK_BIN")) {
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    inputs.files(fileTree("scripts") { include("**/*.py", "**/*.sql") })
}
