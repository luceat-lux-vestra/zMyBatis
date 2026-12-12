package com.algorist.zMyBatis.e2e

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import jdk.jfr.consumer.RecordingFile

/**
 * Diagnostic-only JFR file-write tracing in the disposable Starter IDE process.
 * No shipping plugin hook, global autosave setting or raw recording publication.
 */
internal class MapperSaveTrace(private val pid: String, mapper: Path) {
    private data class Phase(val name: String, val begin: Instant, val end: Instant)
    private val phases = mutableListOf<Phase>()
    private val target = mapper.toAbsolutePath().normalize()
    private val runnerJcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd")

    // The Starter JVM and the IDE's bundled JBR can have different versions.
    // On the Linux runner, derive the latter from the owned process's loaded VM,
    // not from a guessed installation directory. Keep the runner tool as fallback.
    private fun selectJcmd(): Path {
        val bundled = runCatching {
            Files.readAllLines(Path.of("/proc", pid, "maps")).asSequence()
                .mapNotNull { line -> line.indexOf('/').takeIf { it >= 0 }?.let(line::substring) }
                .firstOrNull { it.endsWith("/lib/server/libjvm.so") }
                ?.let { Path.of(it).parent.parent.parent.resolve("bin/jcmd") }
        }.getOrNull()
        if (bundled != null && Files.isExecutable(bundled)) {
            println("ZMYBATIS_SAVE_PROBE jcmd_source=ide_runtime")
            return bundled
        }
        println("ZMYBATIS_SAVE_PROBE jcmd_source=runner_runtime")
        return runnerJcmd
    }

    fun <T> phase(name: String, body: () -> T): T {
        val begin = Instant.now()
        println("ZMYBATIS_SAVE_PROBE phase=$name boundary=begin")
        try {
            return body()
        } finally {
            phases.add(Phase(name, begin, Instant.now()))
            println("ZMYBATIS_SAVE_PROBE phase=$name boundary=end")
        }
    }

    fun record(body: () -> Unit) {
        require(pid.toLong() > 0)
        val jcmd = selectJcmd()
        check(Files.isExecutable(jcmd)) { "JDK jcmd unavailable for disposable IDE diagnostic" }
        val work = Files.createTempDirectory("zmybatis-save-trace-")
        val settings = work.resolve("write.jfc")
        val recording = work.resolve("write.jfr")
        val commandLog = work.resolve("jcmd.log")
        var primary: Throwable? = null
        var started = false
        try {
            Files.writeString(settings, """
                <?xml version="1.0" encoding="UTF-8"?>
                <configuration version="2.0" label="Mapper write diagnostic" description="File write stacks only" provider="zMyBatis">
                  <event name="jdk.FileWrite">
                    <setting name="enabled">true</setting>
                    <setting name="threshold">0 ms</setting>
                    <setting name="stackTrace">true</setting>
                  </event>
                </configuration>
            """.trimIndent())
            val startResponse = command(jcmd, commandLog, "JFR.start", "name=zmybatis_save_probe", "settings=$settings", "maxsize=64m")
            started = startResponse.contains("Started recording")
            val status = command(jcmd, commandLog, "JFR.check", "name=zmybatis_save_probe")
            val running = status.lineSequence().any { line ->
                line.contains("name=zmybatis_save_probe") && line.contains("(running)")
            }
            started = started || running
            check(running) {
                "JFR recording not confirmed: ${safeResponse(startResponse)}; check=${safeResponse(status)}"
            }
            println("ZMYBATIS_SAVE_PROBE recording=running")
            body()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                if (started) {
                    command(jcmd, commandLog, "JFR.stop", "name=zmybatis_save_probe", "filename=$recording")
                    check(Files.isRegularFile(recording) && Files.size(recording) > 0) {
                        "JFR.stop did not produce a recording"
                    }
                    report(recording)
                }
            } catch (diagnosticFailure: Throwable) {
                if (primary != null) primary.addSuppressed(diagnosticFailure) else throw diagnosticFailure
            } finally {
                // The raw JFR and jcmd output can include local paths. Only filtered
                // synthetic mapper write stack metadata is printed to CI.
                for (file in listOf(recording, settings, commandLog, work)) {
                    try {
                        Files.deleteIfExists(file)
                    } catch (cleanupFailure: Exception) {
                        if (primary != null) primary.addSuppressed(cleanupFailure)
                        else println("ZMYBATIS_SAVE_PROBE cleanup_failed type=${cleanupFailure.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private fun command(jcmd: Path, log: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf(jcmd.toString(), pid) + args)
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("jcmd diagnostic timed out: ${args.first()}")
        }
        val response = Files.readString(log)
        check(process.exitValue() == 0) {
            "jcmd diagnostic failed: ${args.first()} exit=${process.exitValue()} response=${safeResponse(response)}"
        }
        return response
    }

    // Keep the actual attach/command error reason for the next diagnosis but
    // redact absolute filesystem paths and bound the output. No raw JFR/log upload.
    private fun safeResponse(response: String): String =
        response.replace(Regex("""/[^\s:;,]+"""), "<path>")
            .replace(Regex("""\s+"""), " ")
            .take(1200)

    private fun report(file: Path) {
        val counts = mutableMapOf<String, Int>()
        RecordingFile(file).use { recording ->
            while (recording.hasMoreEvents()) {
                val event = recording.readEvent()
                if (event.eventType.name != "jdk.FileWrite") continue
                val path = event.getString("path")?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
                    ?: continue
                // Include common safe-write temporary siblings, not arbitrary IDE writes.
                if (path.parent != target.parent || !path.fileName.toString().startsWith(target.fileName.toString())) continue
                val phase = phases.firstOrNull { !event.startTime.isBefore(it.begin) && !event.startTime.isAfter(it.end) }?.name
                    ?: "between_phases"
                counts[phase] = (counts[phase] ?: 0) + 1
                val stack = event.stackTrace
                println("ZMYBATIS_SAVE_PROBE file_write phase=$phase exact_path=${path == target} stack_present=${stack != null} truncated=${stack?.isTruncated}")
                stack?.frames?.forEach { frame ->
                    println("ZMYBATIS_SAVE_PROBE frame=${frame.method.type.name}.${frame.method.name}:${frame.lineNumber}")
                }
            }
        }
        println("ZMYBATIS_SAVE_PROBE file_write_counts=$counts")
        // No matching event does not prove absence of saving: temp naming, native
        // writes and async VFS boundaries may escape this observation surface.
    }
}
