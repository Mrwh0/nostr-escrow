package com.localpleb.server

import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Host courier only. Never install, stop or reset apps, or choose a default ADB device. */
internal class AndroidBuyer(private val serial: String, private val data: Path, private val mediator: String) {
    private val app = "com.localpleb.shared.asyncbuyer"

    init {
        require(!serial.startsWith("emulator-")) { "Select a physical Android phone" }
        check(adb("shell", "getprop", "ro.kernel.qemu").trim() in setOf("", "0")) {
            "Virtual Android targets are disabled"
        }
    }

    private fun adb(vararg args: String, input: String = ""): String {
        require(serial.isNotBlank())
        val log = data.resolve("buyer.log")
        val child = ProcessBuilder(listOf("adb", "-s", serial) + args)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        child.outputStream.bufferedWriter().use { it.write(input) }
        check(child.waitFor(90, TimeUnit.SECONDS) && child.exitValue() == 0) { "ADB failed: see $log" }
        return Files.readString(log)
    }

    fun exchange(step: String, vararg fields: Pair<String, String>): Map<String, String> {
        val input = Json.encodeToString(mapOf(*fields) + ("mediator" to mediator))
        adb("shell", "-T", "run-as", app, "tee", "cache/device-in", input = input)
        val status = adb("shell", "am", "instrument", "-w", "-e", "step", step,
            "-e", "class", "com.localpleb.shared.AsyncBuyerTest", "$app/androidx.test.runner.AndroidJUnitRunner")
        check("OK (1 test)" in status) { "Android $step failed: see ${data.resolve("buyer.log")}" }
        return Json.decodeFromString(adb("exec-out", "run-as", app, "cat", "cache/device-out"))
    }
}
