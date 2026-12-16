package com.algorist.zMyBatis.execution

import com.intellij.database.DatabaseBundle
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.console.session.DatabaseSession
import com.intellij.database.console.session.DatabaseSessionManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.openapi.project.Project
import com.intellij.database.script.ScriptModel
import com.intellij.database.settings.DatabaseSettings
import com.intellij.database.util.SearchPath
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.Consumer
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #592 test-only compatibility guard. Inspect exact SDK class resources with the build JDK.
 * No private invocation, production reflection, query execution or user data.
 * Absence of a restriction is not a vendor maintenance/support promise.
 */
private object NativeConsoleBinaryDiagnostics {
    data class SelectionArguments(val messageKey: String, val flag: Boolean)
    private data class Member(val name: String, val descriptor: String, val lines: List<String>)

    class BinaryView(output: String) {
        private val lines = output.lines()
        private val start = lines.indexOf("{")
        private val end = lines.indexOf("}")
        private val utf8 = lines.mapNotNull { line ->
            Regex("""^\s*#(\d+)\s+=\s+Utf8\s+(\S+)\s*$""").matchEntire(line)?.let {
                it.groupValues[1] to it.groupValues[2]
            }
        }.toMap()

        init {
            check(start >= 0 && end > start) { "unrecognized javap class body" }
        }

        private fun annotations(block: List<String>, attributeIndent: Int): Set<String> = buildSet {
            val attribute = Regex("""^\s*Runtime(?:Visible|Invisible)(?:Type|Parameter)?Annotations:\s*$""")
            val entry = Regex("""^\s*\d+:\s+#(\d+)\(.*$""")
            var indentation: Int? = null
            for (line in block) {
                val depth = line.indexOfFirst { !it.isWhitespace() }
                if (attribute.matches(line)) {
                    indentation = depth.takeIf { it == attributeIndent }
                    continue
                }
                val active = indentation ?: continue
                if (line.isNotBlank() && depth <= active) {
                    indentation = null
                    continue
                }
                val match = entry.matchEntire(line) ?: continue
                val descriptor = checkNotNull(utf8[match.groupValues[1]]) { "missing annotation descriptor" }
                check(descriptor.startsWith("L") && descriptor.endsWith(";")) { "invalid annotation descriptor" }
                add(descriptor.removePrefix("L").removeSuffix(";").replace('/', '.'))
            }
        }

        fun classAnnotations(): Set<String> = annotations(lines.subList(end + 1, lines.size), 0)

        private fun members(): List<Member> {
            val body = lines.subList(start + 1, end)
            val headers = body.indices.filter { index ->
                val line = body[index]
                line.startsWith("  ") && !line.startsWith("   ") && line.endsWith(";")
            }
            return headers.mapIndexedNotNull { index, begin ->
                val section = body.subList(begin, headers.getOrElse(index + 1) { body.size })
                val descriptor = section.firstOrNull { it.startsWith("    descriptor: ") }
                    ?.substringAfter("descriptor: ") ?: return@mapIndexedNotNull null
                val name = section.first().trim().removeSuffix(";").substringBefore('(').substringAfterLast(' ')
                Member(name, descriptor, section)
            }
        }

        private fun member(name: String, descriptor: String): Member =
            members().singleOrNull { it.name == name && it.descriptor == descriptor }
                ?: error("exact binary member missing: $name $descriptor")

        // Diagnostic inventory only. Read exact pinned bytecode without loading or
        // invoking internal Database Tools lifecycle implementation classes.
        fun reportLifecycleEdges(owner: String, names: Regex) {
            val declaration = lines.take(start).firstOrNull { it.startsWith("public ") ||
                it.startsWith("final ") || it.startsWith("abstract ") }
            println("ZMYBATIS_592_LIFECYCLE type=$owner declaration=$declaration")
            for (member in members().filter { names.containsMatchIn(it.name) }) {
                val flags = member.lines.firstOrNull { it.trimStart().startsWith("flags:") }?.trim()
                println("ZMYBATIS_592_LIFECYCLE member=$owner.${member.name} " +
                    "descriptor=${member.descriptor} $flags annotations=" +
                    memberAnnotations(member.name, member.descriptor).sorted())
                val startCode = member.lines.indexOf("    Code:")
                if (startCode < 0) continue
                val instructions = member.lines.drop(startCode + 1).takeWhile {
                    it.isBlank() || it.startsWith("      ")
                }.filter { line ->
                    Regex("""^\s*\d+:\s+\S+.*$""").matches(line) &&
                        ("// Method " in line || "// InterfaceMethod " in line ||
                            "// Field " in line || "// InvokeDynamic " in line)
                }
                for (instruction in instructions.take(60)) {
                    println("ZMYBATIS_592_LIFECYCLE edge=$owner.${member.name} ${instruction.trim()}")
                }
                if (instructions.size > 60) {
                    println("ZMYBATIS_592_LIFECYCLE truncated=$owner.${member.name} count=${instructions.size}")
                }
            }
        }

        fun memberAnnotations(name: String, descriptor: String): Set<String> =
            annotations(member(name, descriptor).lines, 4)

        // Positive control: prove the compiler actually emitted the annotation
        // in Code, rather than merely asserting absence from the API signature.
        fun codeAnnotations(name: String, descriptor: String): Set<String> =
            annotations(member(name, descriptor).lines, 6)

        fun selectionArguments(name: String, descriptor: String): SelectionArguments {
            val section = member(name, descriptor).lines
            val start = section.indexOf("    Code:")
            check(start >= 0) { "wrapper code unavailable" }
            val code = section.drop(start + 1).takeWhile {
                it.isBlank() || it.startsWith("      ")
            }
            check(code.none { it.trim() == "Exception table:" }) { "unexpected wrapper exception handler" }
            val instructions = code.mapNotNull { line ->
                Regex("""^\s*(\d+):\s+([a-z][a-z0-9_]*)\b(.*)$""").matchEntire(line)
            }
            check(instructions.isNotEmpty() && instructions.first().groupValues[1] == "0")
            val call = instructions.indices.singleOrNull { index ->
                instructions[index].groupValues[3].contains(
                    "Method chooseStatements:(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;" +
                        "Ljava/lang/String;ZLcom/intellij/util/Consumer;)V"
                )
            } ?: error("wrapper selection call is not unique")
            // Account for the entire prefix, not just the call suffix. The
            // prior SDK inventory shows two reportNull calls before argument construction.
            // Accept only the two-null-guard shape; verify it against the actual SDK.
            check(call == 17 && call == instructions.lastIndex - 1) {
                "unexpected wrapper instruction count or additional control flow"
            }
            val prefix = instructions.take(8)
            for (index in 0..1) {
                val guard = prefix.subList(index * 4, index * 4 + 4)
                val next = instructions[index * 4 + 4].groupValues[1]
                check(guard[0].groupValues[2] == "aload_$index" &&
                    guard[1].groupValues[2] == "ifnonnull" &&
                    guard[1].groupValues[3].trim() == next &&
                    guard[2].groupValues[2] in setOf("bipush", "sipush", "ldc", "ldc_w",
                        "iconst_0", "iconst_1", "iconst_2", "iconst_3", "iconst_4", "iconst_5") &&
                    guard[3].groupValues[2] == "invokestatic" &&
                    guard[3].groupValues[3].contains("Method \$\$\$reportNull\$\$\$0:(I)V")) {
                    "unexpected wrapper null guard $index"
                }
            }
            val tail = instructions.subList(call - 9, call + 2)
            val ops = tail.map { it.groupValues[2] }
            check(ops[0] == "aload_1" && ops[1] in setOf("ldc", "ldc_w") &&
                ops.subList(2, 5) == listOf("iconst_0", "anewarray", "invokestatic") &&
                ops[5] in setOf("iconst_0", "iconst_1") &&
                ops.subList(6, 11) == listOf("aload_1", "aload_0", "invokedynamic", "invokestatic", "return")) {
                "wrapper selection argument construction changed: $ops"
            }
            check(tail[3].groupValues[3].contains("// class java/lang/Object"))
            check(tail[4].groupValues[3].contains(
                "Method com/intellij/database/DatabaseBundle.message:(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;"
            ))
            check(tail[8].groupValues[3].contains(
                "consume:(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;" +
                    "Lcom/intellij/database/console/JdbcConsole;)Lcom/intellij/util/Consumer;"
            ))
            val key = tail[1].groupValues[3].substringAfter("// String ", "").trim()
            check(key.matches(Regex("[A-Za-z0-9_.-]+"))) { "wrapper message key unavailable" }
            return SelectionArguments(key, ops[5] == "iconst_1")
        }
    }

    class Inspector(private val work: Path) {
        private val executable = Path.of(checkNotNull(System.getProperty("zmybatis.diagnostic.buildJavaHome")) {
            "SDK binary compatibility test requires the Gradle build JDK; run the configured test task"
        })
            .resolve("bin").resolve(if (System.getProperty("os.name").startsWith("Windows")) "javap.exe" else "javap")
        private val cache = mutableMapOf<Pair<Class<*>, String>, BinaryView?>()

        init {
            check(Files.isRegularFile(executable) && Files.isExecutable(executable)) { "build JDK javap unavailable" }
            val version = runJavap(listOf("-version"), "version").trim()
            check(version.matches(Regex("""[0-9][A-Za-z0-9.+_-]*"""))) { "unexpected javap version output" }
            println("ZMYBATIS_592_BINARY javap_version=$version")
        }

        private fun runJavap(arguments: List<String>, purpose: String): String {
            val output = work.resolve("javap.txt")
            val process = ProcessBuilder(listOf(executable.toString()) + arguments)
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(output.toFile()).start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS)) { "javap timeout: $purpose" }
                check(process.exitValue() == 0) { "javap failed: $purpose" }
                return Files.readString(output)
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(5, TimeUnit.SECONDS)) { "javap did not terminate" }
                }
            }
        }

        fun inspect(anchor: Class<*>, binaryName: String, required: Boolean): BinaryView? {
            val key = anchor to binaryName
            if (!cache.containsKey(key)) {
                val resource = "/" + binaryName.replace('.', '/') + ".class"
                val stream = anchor.getResourceAsStream(resource)
                cache[key] = if (stream == null) null else {
                    val file = work.resolve("sdk.class")
                    stream.use { Files.copy(it, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                    BinaryView(runJavap(listOf("-v", "-p", file.toString()), binaryName))
                }
            }
            val result = cache[key]
            check(!required || result != null) { "SDK resource missing: $binaryName" }
            return result
        }
    }

    fun <T> withInspector(body: (Inspector) -> T): T {
        val work = Files.createTempDirectory("zmybatis-native-binary-")
        var primary: Throwable? = null
        try {
            return body(Inspector(work))
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                Files.walk(work).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            } catch (cleanup: Exception) {
                if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    fun methodDescriptor(method: Method): String =
        MethodType.methodType(method.returnType, method.parameterTypes.toList()).toMethodDescriptorString()

    fun exactMethod(owner: Class<*>, name: String, vararg parameters: String): Method =
        owner.methods.single { it.name == name && it.parameterTypes.map { parameter -> parameter.name } == parameters.toList() }

    fun wrapperSelectionArguments(): SelectionArguments = withInspector { inspector ->
        val method = exactMethod(JdbcConsoleProvider::class.java, "doRunQueryInConsole",
            "com.intellij.database.console.JdbcConsole",
            "com.intellij.database.console.JdbcConsoleProvider" + '$' + "Info")
        val view = checkNotNull(inspector.inspect(method.declaringClass, method.declaringClass.name, true))
        view.selectionArguments(method.name, methodDescriptor(method))
    }
}

class NativeConsoleBinaryAdmissionProbeTest {
    private fun restricted(annotations: Set<String>): Set<String> = annotations.filterTo(sortedSetOf()) {
        it in setOf(
            "org.jetbrains.annotations.ApiStatus" + '$' + "Internal",
            "org.jetbrains.annotations.ApiStatus" + '$' + "Experimental",
            "org.jetbrains.annotations.ApiStatus" + '$' + "Obsolete",
            "org.jetbrains.annotations.ApiStatus" + '$' + "ScheduledForRemoval",
            "org.jetbrains.annotations.ApiStatus" + '$' + "OverrideOnly",
        )
    }

    /**
     * Candidate target-drift guard discovery only. Do not invoke SDK members
     * or treat presence of a public signature as a runtime/semantic guarantee.
     */
    @Test
    fun inventoryConsoleTargetObservationSurface() = NativeConsoleBinaryDiagnostics.withInspector { inspector ->
        val owner = JdbcConsole::class.java
        for (name in listOf("getSession", "getSearchPath")) {
            val candidates = owner.methods.filter {
                it.name == name && it.parameterCount == 0 && !it.isBridge && !it.isSynthetic
            }
            if (candidates.size != 1) {
                println("ZMYBATIS_592_BINARY target_inventory member=$name public_candidates=" + candidates.size +
                    " admission=unverified")
                continue
            }
            val method = candidates.single()
            val declaring = method.declaringClass
            val signatureTypes = listOf(declaring, method.returnType, owner).distinct()
            val restrictions = mutableSetOf<String>()
            for (type in signatureTypes) {
                val view = checkNotNull(inspector.inspect(type, type.name, true))
                val pkg = inspector.inspect(type, type.packageName + ".package-info", false)
                if (!Modifier.isPublic(type.modifiers)) restrictions.add(type.name + ":nonpublic")
                restricted(view.classAnnotations() + pkg?.classAnnotations().orEmpty()).forEach {
                    restrictions.add(type.name + ":" + it)
                }
            }
            val view = checkNotNull(inspector.inspect(declaring, declaring.name, true))
            val descriptor = NativeConsoleBinaryDiagnostics.methodDescriptor(method)
            restricted(view.memberAnnotations(method.name, descriptor)).forEach {
                restrictions.add(method.name + ":" + it)
            }
            // Interface Class.getMethods() need not include Object methods.
            // An absent equality declaration does not establish identity or
            // structural equality for an actual runtime implementation.
            val equalityDeclarations = method.returnType.methods.filter {
                it.name == "equals" && it.parameterTypes.toList() == listOf(Any::class.java)
            }.map { it.declaringClass.name }.distinct().sorted()
            println("ZMYBATIS_592_BINARY target_inventory member=$name declaring=" + declaring.name +
                " descriptor=$descriptor restrictions=" + restrictions.sorted() +
                " return_interface=" + method.returnType.isInterface +
                " equality_declarations=" + equalityDeclarations +
                " semantics=unverified")
        }
    }

    @Test
    fun inventoryPinnedNativeDispatchBinaryMetadata() = NativeConsoleBinaryDiagnostics.withInspector { inspector ->
        val statementType = ScriptModel::class.java.declaredClasses.single { it.simpleName == "StatementIt" }
        val targetGetters = listOf("getSession", "getSearchPath").map { name ->
            JdbcConsole::class.java.methods.single {
                it.name == name && it.parameterCount == 0 && !it.isBridge && !it.isSynthetic
            }
        }
        val direct = targetGetters + listOf(
            NativeConsoleBinaryDiagnostics.exactMethod(SearchPath::class.java, "equals", "java.lang.Object"),
            NativeConsoleBinaryDiagnostics.exactMethod(ScriptModel::class.java, "getTextRange"),
            NativeConsoleBinaryDiagnostics.exactMethod(ScriptModel::class.java, "statements"),
            NativeConsoleBinaryDiagnostics.exactMethod(statementType, "rangeOffset"),
            NativeConsoleBinaryDiagnostics.exactMethod(statementType, "range"),
            NativeConsoleBinaryDiagnostics.exactMethod(JdbcConsole::class.java, "beforeExecuteQueries", "com.intellij.database.script.ScriptModel"),
            NativeConsoleBinaryDiagnostics.exactMethod(JdbcConsole::class.java, "executeQueries", "com.intellij.openapi.editor.Editor",
                "com.intellij.database.script.ScriptModel", "com.intellij.database.settings.DatabaseSettings" + '$' + "ExecOption"),
        )
        val comparison = listOf(
            NativeConsoleBinaryDiagnostics.exactMethod(JdbcConsoleProvider::class.java, "doRunQueryInConsole", "com.intellij.database.console.JdbcConsole",
                "com.intellij.database.console.JdbcConsoleProvider" + '$' + "Info"),
            NativeConsoleBinaryDiagnostics.exactMethod(JdbcConsoleProvider::class.java, "chooseStatements", "com.intellij.database.console.JdbcConsoleProvider" + '$' + "Info",
                "java.lang.String", "boolean", "com.intellij.util.Consumer"),
        )
        val factory = NativeConsoleBinaryDiagnostics.exactMethod(JdbcConsoleProvider::class.java, "findScriptModelNoInject",
            "com.intellij.openapi.project.Project", "com.intellij.psi.PsiFile", "com.intellij.openapi.editor.Editor",
            "com.intellij.openapi.util.TextRange", "com.intellij.database.settings.DatabaseSettings" + '$' + "ExecOption")
        val fields = listOf("editor", "model", "execOption").map { factory.returnType.getField(it) }
        // Membership ABI observed on the pinned SDK in CI 49559703217.
        // Include it in the independent golden signature inventory below.
        val membership = listOf(
            DatabaseSessionManager::class.java.methods.single { method ->
                method.name == "getSessions" && method.parameterCount == 2 &&
                    !method.isBridge && !method.isSynthetic &&
                    method.parameterTypes[0].isAssignableFrom(Project::class.java) &&
                    method.parameterTypes[1].isAssignableFrom(LocalDataSource::class.java)
            },
            NativeConsoleBinaryDiagnostics.exactMethod(DatabaseSession::class.java, "getClients"),
        )
        // The production Kotlin call sites compile against the SDK's actual
        // return types. Membership inspection must not impose an unrelated
        // Java collection interface (Kotlin any() also supports arrays).
        membership.forEach { method ->
            println("ZMYBATIS_592_BINARY membership_signature=" + method.declaringClass.name + "." + method.name +
                " descriptor=" + NativeConsoleBinaryDiagnostics.methodDescriptor(method) +
                " static=" + Modifier.isStatic(method.modifiers))
            assertTrue("membership declaration must be public", Modifier.isPublic(method.modifiers))
        }
        val production = direct + factory + membership
        val methods = production + comparison
        val pinnedMethods = methods
        // Golden ABI contract from the qualified pinned SDK (CI 49366455902 and 49559703217).
        // Do not derive these expectations from the reflection result under test:
        // a changed return type, declaring owner or field type must fail admission.
        val expectedMethods = mapOf(
            "com.intellij.database.console.session.DatabaseSessionManager.getSessions" to
                "(Lcom/intellij/openapi/project/Project;Lcom/intellij/database/dataSource/LocalDataSource;)Ljava/util/List;",
            "com.intellij.database.console.session.DatabaseSession.getClients" to
                "()[Lcom/intellij/database/console/client/DatabaseSessionClient;",
            "com.intellij.database.console.JdbcConsole.getSession" to
                "()Lcom/intellij/database/console/session/DatabaseSession;",
            "com.intellij.database.console.JdbcConsole.getSearchPath" to
                "()Lcom/intellij/database/util/SearchPath;",
            "com.intellij.database.util.SearchPath.equals" to "(Ljava/lang/Object;)Z",
            "com.intellij.database.script.ScriptModel.getTextRange" to "()Lcom/intellij/openapi/util/TextRange;",
            "com.intellij.database.script.ScriptModel.statements" to "()Lcom/intellij/util/containers/JBIterable;",
            "com.intellij.database.script.ScriptModel\$ModelIt.rangeOffset" to "()J",
            "com.intellij.database.script.ScriptModel\$ModelIt.range" to "()Lcom/intellij/openapi/util/TextRange;",
            "com.intellij.database.console.JdbcConsole.beforeExecuteQueries" to
                "(Lcom/intellij/database/script/ScriptModel;)Z",
            "com.intellij.database.console.JdbcConsole.executeQueries" to
                "(Lcom/intellij/openapi/editor/Editor;Lcom/intellij/database/script/ScriptModel;" +
                    "Lcom/intellij/database/settings/DatabaseSettings\$ExecOption;)V",
            "com.intellij.database.console.JdbcConsoleProvider.findScriptModelNoInject" to
                "(Lcom/intellij/openapi/project/Project;Lcom/intellij/psi/PsiFile;Lcom/intellij/openapi/editor/Editor;" +
                    "Lcom/intellij/openapi/util/TextRange;Lcom/intellij/database/settings/DatabaseSettings\$ExecOption;)" +
                    "Lcom/intellij/database/console/JdbcConsoleProvider\$Info;",
            "com.intellij.database.console.JdbcConsoleProvider.doRunQueryInConsole" to
                "(Lcom/intellij/database/console/JdbcConsole;Lcom/intellij/database/console/JdbcConsoleProvider\$Info;)V",
            "com.intellij.database.console.JdbcConsoleProvider.chooseStatements" to
                "(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;Ljava/lang/String;ZLcom/intellij/util/Consumer;)V",
        )
        val expectedFields = mapOf(
            "com.intellij.database.console.JdbcConsoleProvider\$Info.editor" to "Lcom/intellij/openapi/editor/ex/EditorEx;",
            "com.intellij.database.console.JdbcConsoleProvider\$Info.model" to "Lcom/intellij/database/script/ScriptModel;",
            "com.intellij.database.console.JdbcConsoleProvider\$Info.execOption" to
                "Lcom/intellij/database/settings/DatabaseSettings\$ExecOption;",
        )
        val actualMethods = pinnedMethods.associate { method ->
            method.declaringClass.name + "." + method.name to NativeConsoleBinaryDiagnostics.methodDescriptor(method)
        }
        val actualFields = fields.associate { field ->
            field.declaringClass.name + "." + field.name to
                MethodType.methodType(field.type).toMethodDescriptorString().removePrefix("()")
        }
        assertEquals("native ABI method inventory must not collapse overloads", pinnedMethods.size, actualMethods.size)
        assertEquals("native ABI field inventory must not collapse members", fields.size, actualFields.size)
        assertEquals("qualified native method signatures changed", expectedMethods, actualMethods)
        assertEquals("qualified native field signatures changed", expectedFields, actualFields)
        val staticMethods = pinnedMethods.filter { Modifier.isStatic(it.modifiers) }
            .map { it.declaringClass.name + "." + it.name }.toSet()
        assertEquals("qualified native static access changed", setOf(
            "com.intellij.database.console.session.DatabaseSessionManager.getSessions",
            "com.intellij.database.console.JdbcConsoleProvider.findScriptModelNoInject",
            "com.intellij.database.console.JdbcConsoleProvider.doRunQueryInConsole",
            "com.intellij.database.console.JdbcConsoleProvider.chooseStatements",
        ), staticMethods)
        assertTrue("qualified native Info fields must be instance fields", fields.none { Modifier.isStatic(it.modifiers) })
        println("ZMYBATIS_592_BINARY qualified_abi=verified methods=" + actualMethods.size + " fields=" + actualFields.size)
        val primaryTypes = (listOf(JdbcConsole::class.java) + production.flatMap {
            listOf(it.declaringClass, it.returnType) + it.parameterTypes
        } + fields.flatMap { listOf(it.declaringClass, it.type) })
            .map { type -> generateSequence(type) { it.componentType }.last() }
            .filter { it.name.startsWith("com.intellij.") }.toSet()
        val types = linkedSetOf<Class<*>>()
        fun visit(type: Class<*>) {
            if (!type.name.startsWith("com.intellij.") || !types.add(type)) return
            type.enclosingClass?.let(::visit)
            // Report Database Tools ancestry separately; avoid traversing
            // the entire unrelated platform Editor/PSI inheritance graph.
            type.superclass?.takeIf { it.name.startsWith("com.intellij.database.") }?.let(::visit)
            type.interfaces.filter { it.name.startsWith("com.intellij.database.") }.forEach(::visit)
        }
        primaryTypes.forEach(::visit)
        (listOf(JdbcConsoleProvider::class.java) + (comparison + factory).flatMap {
            listOf(it.declaringClass, it.returnType) + it.parameterTypes
        } + fields.map { it.type }).forEach(::visit)
        val mandatoryTypes = primaryTypes.flatMap { type ->
            generateSequence(type) { it.enclosingClass }.toList()
        }.toSet()
        val restrictions = mutableListOf<String>()
        for (type in types.sortedBy { it.name }) {
            val view = checkNotNull(inspector.inspect(type, type.name, true))
            val annotations = view.classAnnotations()
            val pkg = inspector.inspect(type, type.packageName + ".package-info", false)
            val packageAnnotations = pkg?.classAnnotations().orEmpty()
            val directSurface = type in mandatoryTypes
            println("ZMYBATIS_592_BINARY type=" + type.name + " direct_surface=$directSurface " +
                "public=" + Modifier.isPublic(type.modifiers) + " annotations=" + annotations.sorted() +
                " package_info=" + (pkg != null) + " package_annotations=" + packageAnnotations.sorted())
            if (directSurface) {
                if (!Modifier.isPublic(type.modifiers)) restrictions.add(type.name + ":nonpublic")
                restricted(annotations + packageAnnotations).forEach { restrictions.add(type.name + ":" + it) }
            }
        }
        for (method in methods) {
            val descriptor = NativeConsoleBinaryDiagnostics.methodDescriptor(method)
            val view = checkNotNull(inspector.inspect(method.declaringClass, method.declaringClass.name, true))
            val annotations = view.memberAnnotations(method.name, descriptor)
            val directSurface = method in production
            println("ZMYBATIS_592_BINARY member=" + method.declaringClass.name + "." + method.name +
                " descriptor=$descriptor direct_surface=$directSurface annotations=" + annotations.sorted())
            if (directSurface) restricted(annotations).forEach { restrictions.add(method.name + ":" + it) }
        }
        for (field in fields) {
            val descriptor = MethodType.methodType(field.type).toMethodDescriptorString().removePrefix("()")
            val view = checkNotNull(inspector.inspect(field.declaringClass, field.declaringClass.name, true))
            val annotations = view.memberAnnotations(field.name, descriptor)
            println("ZMYBATIS_592_BINARY field=" + field.declaringClass.name + "." + field.name +
                " descriptor=$descriptor direct_surface=true annotations=" + annotations.sorted())
            restricted(annotations).forEach { restrictions.add(field.declaringClass.name + "." + field.name + ":" + it) }
        }
        println("ZMYBATIS_592_BINARY direct_restrictions=" + restrictions.sorted() +
            " vendor_support=unverified selection_parity=unverified search_path_parity=unverified")
        assertTrue("direct native surface has a prohibited or unstable API marker: $restrictions", restrictions.isEmpty())

        // The real PostgreSQL differential showed identical SDK view retention
        // with and without the adapter. Inspect the owner/close/dispose call edges
        // before proposing a lifecycle fix; do not invoke a discovered API.
        val viewPackage = "com.intellij.database.console.session."
        val lifecycleOwners = listOf(
            JdbcConsole::class.java.name,
            viewPackage + "DatabaseSessionViewService",
            viewPackage + "DatabaseSessionViewServiceImpl",
            viewPackage + "DatabaseSessionViewServiceImpl\$MyLanguageConsoleImpl",
            viewPackage + "DatabaseSessionViewServiceImpl\$MyAutoClosableLanguageConsoleImpl",
            viewPackage + "DatabaseClientLogViewBase",
        )
        val lifecycleNames = Regex("getView|getClientView|destroy|dispose|close|remove|detach|release|session|client|init|^key$", RegexOption.IGNORE_CASE)
        for (owner in lifecycleOwners) {
            val binary = inspector.inspect(JdbcConsole::class.java, owner, false)
            if (binary == null) {
                println("ZMYBATIS_592_LIFECYCLE type=$owner resource=absent")
            } else {
                binary.reportLifecycleEdges(owner, lifecycleNames)
            }
        }
        println("ZMYBATIS_592_LIFECYCLE diagnostic_only=true owner_contract=unverified")
    }

    @Test
    fun wrapperControlFlowRejectsUnrecognizedPrologue() {
        // Synthetic javap control, not a claim about the actual SDK bytes.
        val descriptor = "(Lcom/intellij/database/console/JdbcConsole;" +
            "Lcom/intellij/database/console/JdbcConsoleProvider\$Info;)V"
        val selector = "Method chooseStatements:(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;" +
            "Ljava/lang/String;ZLcom/intellij/util/Consumer;)V"
        val reportNull = "Method \$\$\$reportNull\$\$\$0:(I)V"
        val fixture = """
            |{
            |  public static void doRunQueryInConsole(java.lang.Object, java.lang.Object);
            |    descriptor: $descriptor
            |    Code:
            |       0: aload_0
            |       1: ifnonnull 9
            |       4: bipush 10
            |       6: invokestatic #1 // $reportNull
            |       9: aload_1
            |      10: ifnonnull 18
            |      13: bipush 11
            |      15: invokestatic #1 // $reportNull
            |      18: aload_1
            |      19: ldc #2 // String fixture.message
            |      21: iconst_0
            |      22: anewarray #3 // class java/lang/Object
            |      25: invokestatic #4 // Method com/intellij/database/DatabaseBundle.message:(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;
            |      28: iconst_1
            |      29: aload_1
            |      30: aload_0
            |      31: invokedynamic #5 // InvokeDynamic #0:consume:(Lcom/intellij/database/console/JdbcConsoleProvider${'$'}Info;Lcom/intellij/database/console/JdbcConsole;)Lcom/intellij/util/Consumer;
            |      36: invokestatic #6 // $selector
            |      39: return
            |}
        """.trimMargin()
        fun parse(text: String) = NativeConsoleBinaryDiagnostics.BinaryView(text)
            .selectionArguments("doRunQueryInConsole", descriptor)
        val accepted = parse(fixture)
        assertEquals("fixture.message", accepted.messageKey)
        assertTrue(accepted.flag)
        val mutations = listOf(
            fixture.replace("       0: aload_0", "       0: return\n       1: aload_0"),
            fixture.replace("ifnonnull 9", "ifnonnull 39"),
            fixture.replace("ifnonnull 18", "ifeq 18"),
            fixture.replace("      39: return", "      39: return\n      Exception table:"),
        )
        for (mutation in mutations) {
            assertFalse("negative control must differ from fixture", mutation == fixture)
            assertTrue("unexpected wrapper control flow must fail closed",
                runCatching { parse(mutation) }.exceptionOrNull() is IllegalStateException)
        }
        println("ZMYBATIS_592_BINARY wrapper_flow_controls=verified early_return=true branch_bypass=true exception_handler=true")
    }

    @Test
    fun detectsIndependentSignatureAttributesAndExcludesCodeAnnotations() =
        NativeConsoleBinaryDiagnostics.withInspector { inspector ->
            val type = NativeConsoleAnnotationControl::class.java
            val view = checkNotNull(inspector.inspect(type, type.name, true))
            val classMarker = NativeConsoleAnnotationControl.ClassMarker::class.java.name
            val declaration = NativeConsoleAnnotationControl.DeclarationMarker::class.java.name
            val visible = NativeConsoleAnnotationControl.VisibleMarker::class.java.name
            val parameter = NativeConsoleAnnotationControl.ParameterMarker::class.java.name
            val signature = NativeConsoleAnnotationControl.SignatureMarker::class.java.name
            val body = NativeConsoleAnnotationControl.BodyMarker::class.java.name
            assertEquals(setOf(classMarker), view.classAnnotations())
            val text = type.getDeclaredMethod("dispatch", String::class.java)
            val number = type.getDeclaredMethod("dispatch", Int::class.javaPrimitiveType!!)
            assertEquals(setOf(visible), text.declaredAnnotations.map { it.annotationClass.java.name }.toSet())
            val descriptor = NativeConsoleBinaryDiagnostics.methodDescriptor(text)
            assertEquals(setOf(declaration, visible, parameter, signature),
                view.memberAnnotations(text.name, descriptor))
            assertEquals(setOf(body), view.codeAnnotations(text.name, descriptor))
            assertEquals(emptySet<String>(), view.memberAnnotations(
                number.name, NativeConsoleBinaryDiagnostics.methodDescriptor(number)))
            println("ZMYBATIS_592_BINARY parser_control=verified declaration=true parameter=true " +
                "signature_type=true code_excluded=true exact_overload=true")
        }
}

/**
 * Diagnostic comparison only, using the public selector with a recording
 * callback instead of the native execution consumer. No JDBC console or
 * datasource is provisioned, no SQL is dispatched, and no selection dialog
 * is accepted. Generic SQL PSI/default settings only, not DBMS-wide parity.
 */
@Suppress("DEPRECATION")
class NativeConsoleSelectionDifferentialProbeTest : LightJavaCodeInsightFixtureTestCase() {
    fun testExplicitSingleStatementSelectionMatchesWrapperConsumer() {
        val args = NativeConsoleBinaryDiagnostics.wrapperSelectionArguments()
        val message = DatabaseBundle.message(args.messageKey)
        println("ZMYBATIS_592_BINARY wrapper_selection_args=verified flag=" + args.flag + " message_key=" + args.messageKey)
        val cases = linkedMapOf(
            "plain" to "SELECT 1",
            "terminated" to "SELECT 1;",
            "leading_comment" to "-- fixture\nSELECT 1",
            "embedded_comment" to "SELECT /* fixture */ 1",
            "quoted_semicolon" to "SELECT 'a;b'",
        )
        for ((label, sql) in cases) {
            val info = modelFor(sql)
            assertNotNull("script model unavailable for $label (generic SQL fixture)", info)
            val approved = requireNotNull(info)
            val approvedModel = approved.model
            val approvedRange = approvedModel.textRange
            val approvedStatements = approvedModel.statements().toList().map { it.rangeOffset() to it.range() }
            val document = myFixture.editor.document
            val approvedRevision = document.modificationStamp
            val directEligible = isDirectEligible(approved, sql)
            assertTrue("direct single-statement admission differs for $label", directEligible)
            val selected = mutableListOf<ScriptModel<*>>()
            JdbcConsoleProvider.chooseStatements(approved, message, args.flag,
                Consumer<ScriptModel<*>> { model -> selected.add(model) })
            // Deliberately do not pump a chooser or accept an asynchronous
            // selection. The approved single-model path must be synchronous.
            val sameRange = selected.singleOrNull()?.textRange == approvedRange
            val sameStatements = selected.singleOrNull()?.statements()?.toList()?.map {
                it.rangeOffset() to it.range()
            } == approvedStatements
            val sameModel = isApprovedModel(approvedModel, selected.singleOrNull())
            println("ZMYBATIS_592_BINARY selection_case=$label direct_eligible=$directEligible " +
                "callbacks=" + selected.size + " same_model_range=$sameRange same_statement_ranges=$sameStatements " +
                "same_model_identity=$sameModel")
            assertEquals("selection callback count for $label", 1, selected.size)
            assertTrue("wrapper model range differs for $label", sameRange)
            assertTrue("wrapper statement ranges differ for $label", sameStatements)
            assertTrue("wrapper did not return the exact approved model for $label; equivalence unverified", sameModel)
            assertSame("selection must retain approved Info model", approvedModel, approved.model)
            assertSame("selection must retain approved editor", approved.editor, myFixture.editor)
            assertSame("selection must retain approved document", document, myFixture.editor.document)
            assertTrue("selected exact model must remain eligible for production admission",
                isApprovedNativeScript(approved, myFixture.editor as EditorEx, approvedModel, sql))
            assertEquals("selection must not mutate approved SQL", sql, document.text)
            assertEquals("selection must not change approved revision", approvedRevision, document.modificationStamp)
        }
        println("ZMYBATIS_592_BINARY selection_parity=bounded_generic_single_sql exact_model_identity=true " +
            "database_dialect_parity=unverified search_path_parity=unverified")
    }

    /**
     * The pinned legacy selector returned the full original model in #612
     * CI49283951690. Require that behavior for the admitted multi-statement
     * fixture; a recording consumer never dispatches or accepts a chooser.
     */
    fun testLegacyExplicitMultiStatementSelectionMatchesFullModelAdmission() {
        val sql = "SELECT 1; SELECT 2"
        val info = requireNotNull(modelFor(sql))
        val model = info.model
        val editor = myFixture.editor as EditorEx
        val document = editor.document
        val revision = document.modificationStamp
        val approvedRange = model.textRange
        val ranges = model.statements().toList().map { it.rangeOffset() to it.range() }
        assertTrue("fixture must contain multiple native statements", ranges.size > 1)
        assertEquals(TextRange(0, sql.length), approvedRange)
        assertTrue("complete nonempty multi-statement model must be admitted",
            isApprovedNativeScript(info, editor, model, sql))
        assertFalse("admission must reject an approved-text/range mismatch",
            isApprovedNativeScript(info, editor, model, sql + " "))

        val args = NativeConsoleBinaryDiagnostics.wrapperSelectionArguments()
        val option = info.execOption
        val inside = option.javaClass.getField("execInside").getInt(option)
        val outside = option.javaClass.getField("execOutside").getInt(option)
        val selected = mutableListOf<ScriptModel<*>>()
        JdbcConsoleProvider.chooseStatements(info, DatabaseBundle.message(args.messageKey), args.flag,
            Consumer<ScriptModel<*>> { selected.add(it) })
        val returned = selected.singleOrNull()
        val returnedRanges = returned?.statements()?.toList()?.map { it.rangeOffset() to it.range() }
        val sameRange = returned?.textRange == approvedRange
        val sameStatements = returnedRanges == ranges
        val result = when {
            selected.isEmpty() -> "no_synchronous_callback"
            selected.size != 1 -> "multiple_callbacks"
            returned === model && sameRange && sameStatements -> "full_exact_model"
            sameRange && sameStatements -> "full_equal_ranges_identity_unverified"
            else -> "different_selection"
        }
        println("ZMYBATIS_592_BINARY multi_statement_legacy_result=$result callbacks=" + selected.size +
            " input_statements=" + ranges.size + " selected_statements=" + (returnedRanges?.size ?: 0) +
            " same_model_range=$sameRange same_statement_ranges=$sameStatements " +
            " exec_inside=$inside exec_outside=$outside product_admitted=true")
        assertEquals("legacy selector must synchronously return one complete exact model", "full_exact_model", result)
        assertSame(model, info.model)
        assertSame(editor, info.editor)
        assertSame(document, editor.document)
        assertEquals(sql, document.text)
        assertEquals(revision, document.modificationStamp)
    }

    // Equal ranges are not sufficient for admission: use the same identity
    // predicate on an independently parsed model, without assuming a PSI
    // representation or invoking the selector for the foreign model.
    fun testSameRangeDifferentModelIsRejected() {
        val approved = requireNotNull(modelFor("SELECT 1", "ApprovedProbe.sql"))
        val approvedModel = approved.model
        val approvedEditor = requireNotNull(approved.editor) as EditorEx
        val document = approvedEditor.document
        val approvedRange = approvedModel.textRange
        val approvedStatementRanges = approvedModel.statements().toList().map { it.rangeOffset() to it.range() }
        assertTrue(isApprovedModel(approvedModel, approvedModel))
        assertFalse(isApprovedModel(approvedModel, null))
        val foreign = requireNotNull(modelFor("SELECT 2", "ForeignProbe.sql"))
        val foreignDocument = requireNotNull(foreign.editor).document
        assertNotSame(document, foreignDocument)
        assertEquals("SELECT 2", foreignDocument.text)
        assertEquals(approvedRange, foreign.model.textRange)
        assertEquals(approvedStatementRanges,
            foreign.model.statements().toList().map { it.rangeOffset() to it.range() })
        assertFalse("equal ranges must not admit a different model", isApprovedModel(approvedModel, foreign.model))
        assertTrue("original model must remain admitted with the same editor and SQL",
            isApprovedNativeScript(approved, approvedEditor, approvedModel, "SELECT 1"))
        assertFalse("production admission must reject foreign model with equal ranges",
            isApprovedNativeScript(approved, approvedEditor, foreign.model, "SELECT 1"))
        println("ZMYBATIS_592_BINARY foreign_model_control=verified same_ranges=true different_document=true")
    }

    // A deliberately sufficient, not necessary, condition. If the SDK
    // returns an equivalent replacement model, this bounded proof fails;
    // that does not establish that the replacement selects different SQL.
    private fun isApprovedModel(approved: ScriptModel<*>, selected: ScriptModel<*>?): Boolean =
        selected === approved

    private fun isDirectEligible(info: JdbcConsoleProvider.Info, sql: String): Boolean =
        isApprovedNativeScript(info, myFixture.editor as EditorEx, info.model, sql)

    private fun modelFor(sql: String, name: String = "SelectionProbe.sql"): JdbcConsoleProvider.Info? {
        val file = myFixture.configureByText(name, sql)
        val editor = myFixture.editor as EditorEx
        editor.selectionModel.setSelection(0, sql.length)
        editor.caretModel.moveToOffset(0)
        PsiDocumentManager.getInstance(project).commitDocument(editor.document)
        return JdbcConsoleProvider.findScriptModelNoInject(project, file, editor,
            TextRange(0, editor.document.textLength), DatabaseSettings.getDefaultExecOption())
    }
}
