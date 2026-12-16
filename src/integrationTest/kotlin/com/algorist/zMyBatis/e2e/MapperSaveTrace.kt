package com.algorist.zMyBatis.e2e

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Properties
import java.util.UUID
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
    private var defaultMapperSaved: Boolean? = null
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

    fun observeDefaultMapperState(saved: Boolean) {
        check(defaultMapperSaved == null) { "duplicate default-policy state observation" }
        defaultMapperSaved = saved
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
        val recordingName = "zmybatis_save_probe_" + UUID.randomUUID().toString().replace("-", "")
        var startAttempted = false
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
            val configuredPath = Properties().apply { load(properties.reader()) }
                .getProperty("idea.config.path")
                ?.let { Path.of(it).toAbsolutePath().normalize() }
            check(configuredPath == config) { "live IDE config identity mismatch" }
            println("ZMYBATIS_SAVE_PROBE ide_config_identity=verified")
            val settingsArg = diagnosticPath("settings", settings)
            startAttempted = true
            val startResponse = command(jcmd, commandLog, "JFR.start", "name=$recordingName", settingsArg, "maxsize=64m")
            started = startResponse.contains("Started recording")
            val status = command(jcmd, commandLog, "JFR.check", "name=$recordingName")
            val running = status.lineSequence().any { line ->
                line.contains("name=$recordingName") && line.contains("(running)")
            }
            started = started || running
            check(running) {
                "JFR recording not confirmed: start_response_withheld=true; check_response_withheld=true"
            }
            println("ZMYBATIS_SAVE_PROBE recording=running")
            body()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                if (started) {
                    val stopRequestedAt = Instant.now()
                    try {
                        command(jcmd, commandLog, "JFR.stop", "name=$recordingName", diagnosticPath("filename", recording))
                        check(Files.isRegularFile(recording) && Files.size(recording) > 0) {
                            "JFR.stop did not produce a recording"
                        }
                    } catch (collectionFailure: Throwable) {
                        // A failed destination or timed-out stop may leave the recorder active.
                        // Stop only this owned recording; keep collection failure primary.
                        try {
                            stopWithoutDump(jcmd, commandLog, recordingName)
                        } catch (stopFailure: Throwable) {
                            collectionFailure.addSuppressed(stopFailure)
                        }
                        throw collectionFailure
                    }
                    report(recording, stopRequestedAt)
                } else if (startAttempted) {
                    // The attach client may time out after the VM created the recording.
                    stopWithoutDump(jcmd, commandLog, recordingName)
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

    // jcmd joins argv before parsing diagnostic-command options inside the VM.
    // Quote paths with spaces; reject characters outside this bounded fixture encoding.
    private fun diagnosticPath(key: String, path: Path): String {
        val value = path.toAbsolutePath().normalize().toString()
        check(value.none { it == '"' || it == '\n' || it == '\r' || it == '\\' }) {
            "unsupported diagnostic path encoding"
        }
        return "$key=\"$value\""
    }

    private fun stopWithoutDump(jcmd: Path, log: Path, name: String) {
        val response = command(jcmd, log, "JFR.stop", "name=$name")
        // jcmd may exit zero on a diagnostic-command error. Check the exact
        // recording again; an absent recording is also a valid cleanup outcome.
        val status = command(jcmd, log, "JFR.check", "name=$name")
        check(status.lineSequence().none { it.contains("name=$name") && it.contains("(running)") } &&
            (response.contains("Stopped recording") ||
                status.lineSequence().any { it.trim() == "Could not find $name." })) {
            "owned recording stop not confirmed"
        }
        println("ZMYBATIS_SAVE_PROBE fallback_stop=verified")
    }

    private fun command(jcmd: Path, log: Path, vararg args: String): String {
        checkOwnedJvm(pid)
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
            "jcmd diagnostic failed: ${args.first()} exit=${process.exitValue()} response_withheld=true"
        }
        return response
    }

    private enum class SaveOrigin { EXECUTION, PLATFORM, AMBIGUOUS, UNKNOWN }

    private fun saveOrigin(frames: List<Pair<String, String>>, complete: Boolean = true): SaveOrigin {
        val execution = frames.any { (type, _) ->
            type.startsWith("com.algorist.zMyBatis.") ||
                type == "com.intellij.database.console.JdbcConsoleProvider" ||
                type.startsWith("com.intellij.database.console.JdbcConsoleProvider$")
        }
        val platform = frames.any { (type, name) ->
            type.startsWith("com.intellij.configurationStore.SaveAndSyncHandlerImpl") &&
                (name == "applicationDeactivated" ||
                    (type.contains("saveDocumentsInBackgroundWriteAction") && name == "invokeSuspend"))
        }
        return when {
            execution && platform -> SaveOrigin.AMBIGUOUS
            execution && complete -> SaveOrigin.EXECUTION
            platform && complete -> SaveOrigin.PLATFORM
            execution || platform -> SaveOrigin.AMBIGUOUS
            else -> SaveOrigin.UNKNOWN
        }
    }

    private fun saveOrigin(event: RecordedEvent): SaveOrigin {
        val stack = event.stackTrace
        return saveOrigin(stack?.frames.orEmpty().map { it.method.type.name to it.method.name },
            complete = stack != null && !stack.isTruncated)
    }

    private fun verifyOriginControls() {
        val platform = "com.intellij.configurationStore.SaveAndSyncHandlerImpl" +
            "$" + "listenIdleAndActivate$" + "2" to "applicationDeactivated"
        val unrelatedWrite = "com.intellij.util.io.SafeFileOutputStream" to "writeData"
        val directSave = "com.algorist.zMyBatis.execution.DatabaseToolsConsoleAdapter" to "performExecution"
        check(saveOrigin(listOf(platform)) == SaveOrigin.PLATFORM)
        check(saveOrigin(listOf(platform), complete = false) == SaveOrigin.AMBIGUOUS)
        check(saveOrigin(listOf(unrelatedWrite)) == SaveOrigin.UNKNOWN)
        check(saveOrigin(listOf(directSave)) == SaveOrigin.EXECUTION)
        check(saveOrigin(listOf(directSave), complete = false) == SaveOrigin.AMBIGUOUS)
        check(saveOrigin(listOf(platform, directSave)) == SaveOrigin.AMBIGUOUS)
        check(saveOrigin(listOf(directSave, platform)) == SaveOrigin.AMBIGUOUS)
        check(saveOrigin(emptyList()) == SaveOrigin.UNKNOWN)
        println("ZMYBATIS_SAVE_PROBE origin_controls=verified unrelated_write=unattributed mixed_or_truncated=ambiguous")
    }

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

    private fun report(file: Path, stopRequestedAt: Instant) {
        val writes = mutableMapOf<String, Int>()
        val requests = mutableMapOf<String, Int>()
        val globalSaveMethods = setOf("saveAllDocuments", "saveAllDocumentsLater", "saveDocumentsInBackgroundWriteAction")
        val controlled = phases.singleOrNull { it.name == "controlled_edit" }
        val calibration = phases.singleOrNull { it.name == "explicit_save_control" }
        val defaultExecution = phases.singleOrNull { it.name == "default_execution" }
        // Recording stops before fixture cleanup. Include the retained tail
        // after the last editor snapshot, rather than mislabel late writes as
        // not exercised. No events from the subsequent explicit cleanup save.
        fun inDefaultWindow(event: RecordedEvent): Boolean =
            defaultExecution != null && !event.endTime.isBefore(defaultExecution.begin)
        var defaultPlatformSaves = 0
        var defaultUnclassifiedSaves = 0
        var defaultAmbiguousSaves = 0
        var defaultForcedSaves = 0
        var defaultExactWrites = 0
        var defaultTailWrites = 0
        var defaultAttributedWrites = 0
        var defaultUnattributedWrites = 0
        var defaultExecutionWrites = 0
        verifyOriginControls()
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
                        // Classify every traced save method, including direct
                        // saveDocument/doSaveDocument, not just global saves.
                        if (inDefaultWindow(event)) {
                            when (saveOrigin(event)) {
                                SaveOrigin.EXECUTION -> defaultForcedSaves++
                                SaveOrigin.PLATFORM -> defaultPlatformSaves++
                                SaveOrigin.AMBIGUOUS -> defaultAmbiguousSaves++
                                SaveOrigin.UNKNOWN -> defaultUnclassifiedSaves++
                            }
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
                        if (inDefaultWindow(event)) {
                            defaultExactWrites++
                            if (defaultExecution != null && event.startTime.isAfter(defaultExecution.end)) {
                                defaultTailWrites++
                            }
                            // Attribute the individual write, never the phase.
                            // Known asynchronous VFS stacks lack request origin.
                            when (saveOrigin(event)) {
                                SaveOrigin.EXECUTION -> defaultExecutionWrites++
                                SaveOrigin.PLATFORM -> defaultAttributedWrites++
                                SaveOrigin.AMBIGUOUS, SaveOrigin.UNKNOWN -> defaultUnattributedWrites++
                            }
                        }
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
        check(defaultExecution != null && calibration.end.isBefore(defaultExecution.begin)) {
            "default-policy observation not reached after controlled calibration"
        }
        check(!stopRequestedAt.isBefore(defaultExecution.end)) { "invalid recording stop boundary" }
        verifyRetainedWindow(file, controlled.begin, stopRequestedAt)
        println("ZMYBATIS_SAVE_PROBE calibration_save_all_count=$calibrationSaveAllCount")
        check(calibrationSaveAllCount > 0 && (writes[calibration.name] ?: 0) > 0) {
            "exact-path calibration unverified: fixture content change alone is insufficient; " +
                "require saveAllDocuments and actual target FileWrite on pinned SDK"
        }
        check(globalSavesBeforeCalibration == 0 && exactWritesBeforeCalibration == 0) {
            "global save or exact mapper write observed during controlled window"
        }
        // saveAllDocuments is calibrated. Other global methods are monitored,
        // but absence of their events is not independently calibrated.
        println("ZMYBATIS_SAVE_PROBE calibrated_preservation=verified calibrated_method=saveAllDocuments")
        println("ZMYBATIS_SAVE_PROBE default_platform_saves=$defaultPlatformSaves default_forced_saves=$defaultForcedSaves " +
            "default_unclassified_saves=$defaultUnclassifiedSaves default_exact_writes=$defaultExactWrites " +
            "default_tail_writes=$defaultTailWrites")
        check(defaultForcedSaves == 0 && defaultUnclassifiedSaves == 0 && defaultExecutionWrites == 0) {
            "execution-origin or unclassified save method, or execution-origin write, during default-policy window"
        }
        val defaultSaved = checkNotNull(defaultMapperSaved) { "default-policy editor state not observed" }
        val missingWriteEvidence = defaultSaved && defaultExactWrites == 0
        val missingMethodEvidence = (defaultSaved || defaultExactWrites > 0) && defaultPlatformSaves == 0
        println("ZMYBATIS_SAVE_PROBE default_ambiguous_saves=$defaultAmbiguousSaves " +
            "missing_method_evidence=$missingMethodEvidence missing_exact_write_evidence=$missingWriteEvidence")
        // Phase-level counts establish co-occurrence only. This diagnostic may
        // complete while the adoption gate remains explicitly INCONCLUSIVE.
        val attribution = when {
            defaultUnattributedWrites > 0 || defaultAmbiguousSaves > 0 ||
                missingWriteEvidence || missingMethodEvidence -> "inconclusive"
            defaultExactWrites == 0 -> "not_exercised"
            defaultAttributedWrites == defaultExactWrites -> "direct_stack_observed"
            else -> error("invalid default write evidence")
        }
        println("ZMYBATIS_SAVE_PROBE default_policy_observation=complete write_attribution=$attribution " +
            "platform_autosave_observed=${defaultPlatformSaves > 0} mapper_write_observed=${defaultExactWrites > 0} " +
            "attributed_writes=$defaultAttributedWrites unattributed_writes=$defaultUnattributedWrites")
    }
}
