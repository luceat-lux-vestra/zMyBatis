package com.algorist.zMyBatis.e2e

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordedMethod
import jdk.jfr.consumer.RecordingFile

/**
 * Diagnostic-only JFR file-write tracing in the disposable Starter IDE process.
 * No shipping plugin hook, global autosave setting or raw recording publication.
 */
internal class MapperSaveTrace(wrapperPid: String, mapper: Path, configDir: Path) {
    private data class Phase(val name: String, val begin: Instant, val end: Instant)
    private val phases = mutableListOf<Phase>()
    private val target = mapper.toAbsolutePath().normalize()
    private val runnerJcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd")
    private val config = configDir.toAbsolutePath().normalize()
    private val wrapper = ProcessHandle.of(wrapperPid.toLong()).orElseThrow()
    private val pid = resolveIdePid()

    // Starter's process ID can identify xvfb-run rather than the IDE JVM.
    // AppStarter logs its actual JVM PID in this fixture's isolated log.
    // Require both unique log identity and ownership by the live Starter tree.
    private fun resolveIdePid(): String {
        val log = config.parent.resolve("log/idea.log")
        val pidLine = Regex("""#c\.i\.p\.i\.b\.AppStarter - PID: ([0-9]+)\s*$""")
        val candidates = Files.lines(log).use { lines ->
            lines.map { pidLine.find(it)?.groupValues?.get(1) }
                .filter { it != null }.distinct().toList()
        }
        val actual = checkNotNull(candidates.singleOrNull()) {
            "expected one JVM PID in owned IDE startup log; count=${candidates.size}"
        }
        checkOwnedJvm(actual)
        println("ZMYBATIS_SAVE_PROBE wrapper_pid=${wrapper.pid()} ide_pid=$actual")
        return actual
    }

    private fun checkOwnedJvm(actual: String) {
        val process = ProcessHandle.of(actual.toLong()).orElseThrow()
        check(wrapper.isAlive && process.isAlive &&
            (process == wrapper || wrapper.descendants().use { descendants -> descendants.anyMatch { it == process } })
        ) { "logged IDE JVM is not a live member of the owned process tree" }
    }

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
        println("ZMYBATIS_SAVE_PROBE phase=$name boundary=begin instant=$begin")
        try {
            return body()
        } finally {
            val end = Instant.now()
            phases.add(Phase(name, begin, end))
            println("ZMYBATIS_SAVE_PROBE phase=$name boundary=end instant=$end")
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
                <configuration version="2.0" label="Mapper write diagnostic" description="Save request and file write stacks" provider="zMyBatis">
                  <event name="jdk.FileWrite">
                    <setting name="enabled">true</setting>
                    <setting name="threshold">0 ms</setting>
                    <setting name="stackTrace">true</setting>
                  </event>
                  <event name="jdk.DataLoss">
                    <setting name="enabled">true</setting>
                  </event>
                  <event name="jdk.MethodTrace">
                    <setting name="enabled">true</setting>
                    <setting name="threshold">0 ms</setting>
                    <setting name="stackTrace">true</setting>
                    <setting name="filter">com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::saveAllDocuments;com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::saveAllDocumentsLater;com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::saveDocuments;com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::saveDocument;com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::saveDocumentAsIs;com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl::doSaveDocument;com.intellij.configurationStore.SaveAndSyncHandlerImpl::saveDocumentsInBackgroundWriteAction</setting>
                  </event>
                </configuration>
            """.trimIndent())
            checkOwnedJvm(pid)
            // Verify the live JVM owns this exact sandbox before starting JFR.
            // Do not print the full properties response.
            val properties = command(jcmd, commandLog, "VM.system_properties")
            val configuredPath = properties.lineSequence()
                .singleOrNull { it.startsWith("idea.config.path=") }
                ?.substringAfter('=')
                ?.let { Path.of(it).toAbsolutePath().normalize() }
            check(configuredPath == config) { "live IDE config identity mismatch" }
            println("ZMYBATIS_SAVE_PROBE ide_config_identity=verified")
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
                if (primary != null) primary.addSuppressed(diagnosticFailure) else {
                    primary = diagnosticFailure
                    throw diagnosticFailure
                }
            } finally {
                // The raw JFR and jcmd output can include local paths. Only filtered
                // synthetic mapper write stack metadata is printed to CI.
                var cleanupError: Throwable? = null
                for (file in listOf(recording, settings, commandLog, work)) {
                    try {
                        Files.deleteIfExists(file)
                    } catch (cleanupFailure: Exception) {
                        val sanitized = IllegalStateException(
                            "raw diagnostic cleanup failed (type=${cleanupFailure.javaClass.simpleName})",
                        )
                        val prior = cleanupError
                        if (prior == null) cleanupError = sanitized else prior.addSuppressed(sanitized)
                    }
                }
                cleanupError?.let { failure ->
                    val prior = primary
                    if (prior != null) prior.addSuppressed(failure) else throw failure
                }
            }
        }
    }

    private fun command(jcmd: Path, log: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf(jcmd.toString(), pid) + args)
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start()
        try {
            check(process.waitFor(30, TimeUnit.SECONDS)) { "jcmd diagnostic timed out: ${args.first()}" }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                check(process.waitFor(10, TimeUnit.SECONDS)) { "jcmd did not terminate" }
            }
        }
        val response = Files.readString(log)
        check(process.exitValue() == 0) {
            val detail = if (args.first() == "VM.system_properties") "<properties withheld>" else safeResponse(response)
            "jcmd diagnostic failed: ${args.first()} exit=${process.exitValue()} response=$detail"
        }
        return response
    }

    // Keep the actual attach/command error reason for the next diagnosis but
    // redact absolute filesystem paths and bound the output. No raw JFR/log upload.
    private fun safeResponse(response: String): String =
        response.replace(Regex("""/[^\s:;,]+"""), "<path>")
            .replace(Regex("""\s+"""), " ")
            .take(1200)

    private fun phaseOf(event: RecordedEvent): String =
        phases.firstOrNull { !event.startTime.isBefore(it.begin) && !event.startTime.isAfter(it.end) }?.name
            ?: "between_phases"

    private fun printStack(event: RecordedEvent) {
        val stack = event.stackTrace
        println("ZMYBATIS_SAVE_PROBE stack_present=${stack != null} truncated=${stack?.isTruncated}")
        stack?.frames?.forEach { frame ->
            println("ZMYBATIS_SAVE_PROBE frame=${frame.method.type.name}.${frame.method.name}:${frame.lineNumber}")
        }
    }

    // JFR v2 finalized chunk headers: OpenJDK jdk-25+36 ChunkHeader.java.
    // A rolling maxsize recording can discard early chunks without DataLoss.
    // Validate actual retained time coverage, not the nominal recording start.
    private fun verifyRetainedWindow(file: Path, begin: Instant, end: Instant) {
        RandomAccessFile(file.toFile(), "r").use { input ->
            val headerSize = 68L
            var offset = 0L
            var firstStart: Instant? = null
            var coveredUntil: Instant? = null
            var chunks = 0
            while (offset < input.length()) {
                check(input.length() - offset >= headerSize) { "incomplete JFR chunk header" }
                input.seek(offset)
                check(input.readInt() == 0x464c5200 && input.readUnsignedShort() == 2) {
                    "unsupported JFR chunk format"
                }
                input.readUnsignedShort() // minor version
                val size = input.readLong()
                check(size >= headerSize && size <= input.length() - offset) { "invalid JFR chunk size" }
                input.readLong() // constant pool offset
                input.readLong() // metadata offset
                val start = Instant.ofEpochSecond(0, input.readLong())
                val duration = input.readLong()
                check(duration > 0) { "invalid JFR chunk duration" }
                val finish = start.plusNanos(duration)
                input.seek(offset + 64)
                check(input.readUnsignedByte() == 0) { "JFR chunk is not finalized" }
                val previous = coveredUntil
                check(previous == null || !start.isAfter(previous)) { "gap in retained JFR chunks" }
                if (firstStart == null) firstStart = start
                coveredUntil = if (previous == null || finish.isAfter(previous)) finish else previous
                offset += size
                chunks++
            }
            val retainedStart = checkNotNull(firstStart) { "no retained JFR chunks" }
            val retainedEnd = checkNotNull(coveredUntil)
            check(!retainedStart.isAfter(begin) && !retainedEnd.isBefore(end)) {
                "retained JFR chunks do not cover controlled edit through explicit save"
            }
            println("ZMYBATIS_SAVE_PROBE retained_window=verified chunks=$chunks start=$retainedStart end=$retainedEnd")
        }
    }

    private fun report(file: Path) {
        val writes = mutableMapOf<String, Int>()
        val requests = mutableMapOf<String, Int>()
        val globalSaveMethods = setOf("saveAllDocuments", "saveAllDocumentsLater", "saveDocumentsInBackgroundWriteAction")
        val controlled = phases.singleOrNull { it.name == "controlled_edit" }
        val calibration = phases.singleOrNull { it.name == "explicit_save_control" }
        // Include intervals that overlap the observation window and all gaps
        // between controlled phases. Setup before controlled_edit is excluded.
        fun inControlledWindow(event: RecordedEvent): Boolean =
            controlled != null && calibration != null &&
                !event.endTime.isBefore(controlled.begin) && event.startTime.isBefore(calibration.begin)
        var calibrationSaveAllCount = 0
        var globalSavesBeforeCalibration = 0
        var exactWritesBeforeCalibration = 0
        var dataLossEvents = 0
        var methodTraceAvailable = false
        RecordingFile(file).use { recording ->
            methodTraceAvailable = recording.readEventTypes().any { it.name == "jdk.MethodTrace" }
            println("ZMYBATIS_SAVE_PROBE method_trace_event_available=$methodTraceAvailable")
            while (recording.hasMoreEvents()) {
                val event = recording.readEvent()
                val phase = phaseOf(event)
                when (event.eventType.name) {
                    "jdk.DataLoss" -> dataLossEvents++
                    "jdk.MethodTrace" -> {
                        // MethodTrace (JDK 25) captures the save call before
                        // asynchronous VFS writes. It does not expose arguments
                        // or prove that a particular request saved our mapper.
                        val method = event.getValue<RecordedMethod>("method")
                        requests[phase] = (requests[phase] ?: 0) + 1
                        if (inControlledWindow(event) && method.name in globalSaveMethods) {
                            globalSavesBeforeCalibration++
                        }
                        if (phase == calibration?.name && method.name == "saveAllDocuments" &&
                            method.type.name == "com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl") {
                            calibrationSaveAllCount++
                        }
                        println("ZMYBATIS_SAVE_PROBE save_method phase=$phase method=${method.type.name}.${method.name} start=${event.startTime} end=${event.endTime}")
                        printStack(event)
                    }
                    "jdk.FileWrite" -> {
                        val path = event.getString("path")?.let {
                            runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull()
                        } ?: continue
                        // Calibrate only the exact target, never arbitrary siblings.
                        if (path != target) continue
                        writes[phase] = (writes[phase] ?: 0) + 1
                        if (inControlledWindow(event)) exactWritesBeforeCalibration++
                        println("ZMYBATIS_SAVE_PROBE file_write phase=$phase exact_path=true start=${event.startTime} end=${event.endTime}")
                        printStack(event)
                    }
                }
            }
        }
        println("ZMYBATIS_SAVE_PROBE save_method_counts=$requests")
        println("ZMYBATIS_SAVE_PROBE file_write_counts=$writes")
        println("ZMYBATIS_SAVE_PROBE global_saves_before_calibration=$globalSavesBeforeCalibration exact_writes_before_calibration=$exactWritesBeforeCalibration data_loss_events=$dataLossEvents")
        check(controlled != null && calibration != null && controlled.end.isBefore(calibration.begin)) {
            "controlled observation or positive control not reached"
        }
        check(methodTraceAvailable && dataLossEvents == 0) { "save-trace method support or recording integrity unverified" }
        verifyRetainedWindow(file, controlled.begin, calibration.end)
        println("ZMYBATIS_SAVE_PROBE calibration_save_all_count=$calibrationSaveAllCount")
        check(calibrationSaveAllCount > 0 && (writes[calibration.name] ?: 0) > 0) {
            "explicit-save calibration must capture saveAllDocuments itself and exact mapper write"
        }
        check(globalSavesBeforeCalibration == 0 && exactWritesBeforeCalibration == 0) {
            "global save or exact mapper write observed during controlled window"
        }
        // saveAllDocuments is calibrated. Other global methods are monitored,
        // but absence of their events is not independently calibrated.
        println("ZMYBATIS_SAVE_PROBE calibrated_preservation=verified calibrated_method=saveAllDocuments")
    }
}
