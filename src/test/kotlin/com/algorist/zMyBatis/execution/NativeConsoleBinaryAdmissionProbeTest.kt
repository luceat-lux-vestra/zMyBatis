package com.algorist.zMyBatis.execution

import com.intellij.database.DatabaseBundle
import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.script.ScriptModel
import com.intellij.database.settings.DatabaseSettings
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #592 diagnostic only. Inspect exact SDK class resources with the build JDK.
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
            val instructions = section.drop(start + 1).takeWhile {
                it.isBlank() || it.startsWith("      ")
            }.mapNotNull { line ->
                Regex("""^\s*\d+:\s+([a-z][a-z0-9_]*)\b(.*)$""").matchEntire(line)
            }
            val call = instructions.indices.singleOrNull { index ->
                instructions[index].groupValues[2].contains(
                    "Method chooseStatements:(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;" +
                        "Ljava/lang/String;ZLcom/intellij/util/Consumer;)V"
                )
            } ?: error("wrapper selection call is not unique")
            // Match the actual straight-line argument construction, not a guessed
            // exec flag. Fail closed on a changed SDK call shape.
            check(call >= 9 && call == instructions.lastIndex - 1)
            val tail = instructions.subList(call - 9, call + 2)
            val ops = tail.map { it.groupValues[1] }
            check(ops[0] == "aload_1" && ops[1] in setOf("ldc", "ldc_w") &&
                ops.subList(2, 5) == listOf("iconst_0", "anewarray", "invokestatic") &&
                ops[5] in setOf("iconst_0", "iconst_1") &&
                ops.subList(6, 11) == listOf("aload_1", "aload_0", "invokedynamic", "invokestatic", "return")) {
                "wrapper selection argument construction changed: $ops"
            }
            check(tail[3].groupValues[2].contains("// class java/lang/Object"))
            check(tail[4].groupValues[2].contains(
                "Method com/intellij/database/DatabaseBundle.message:(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;"
            ))
            check(tail[8].groupValues[2].contains(
                "consume:(Lcom/intellij/database/console/JdbcConsoleProvider\$Info;" +
                    "Lcom/intellij/database/console/JdbcConsole;)Lcom/intellij/util/Consumer;"
            ))
            val key = tail[1].groupValues[2].substringAfter("// String ", "").trim()
            check(key.matches(Regex("[A-Za-z0-9_.-]+"))) { "wrapper message key unavailable" }
            return SelectionArguments(key, ops[5] == "iconst_1")
        }
    }

    class Inspector(private val work: Path) {
        private val executable = Path.of(checkNotNull(System.getProperty("zmybatis.diagnostic.buildJavaHome")))
            .resolve("bin").resolve(if (System.getProperty("os.name").startsWith("Windows")) "javap.exe" else "javap")
        private val cache = mutableMapOf<Pair<Class<*>, String>, BinaryView?>()

        init {
            check(Files.isRegularFile(executable) && Files.isExecutable(executable)) { "build JDK javap unavailable" }
        }

        fun inspect(anchor: Class<*>, binaryName: String, required: Boolean): BinaryView? {
            val key = anchor to binaryName
            if (!cache.containsKey(key)) {
                val resource = "/" + binaryName.replace('.', '/') + ".class"
                val stream = anchor.getResourceAsStream(resource)
                cache[key] = if (stream == null) null else {
                    val file = work.resolve("sdk.class")
                    val output = work.resolve("javap.txt")
                    stream.use { Files.copy(it, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                    val process = ProcessBuilder(executable.toString(), "-v", "-p", file.toString())
                        .redirectErrorStream(true).redirectOutput(output.toFile()).start()
                    try {
                        check(process.waitFor(30, TimeUnit.SECONDS)) { "javap timeout: $binaryName" }
                        check(process.exitValue() == 0) { "javap failed: $binaryName" }
                        BinaryView(Files.readString(output))
                    } finally {
                        if (process.isAlive) {
                            process.destroyForcibly()
                            check(process.waitFor(5, TimeUnit.SECONDS)) { "javap did not terminate" }
                        }
                    }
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

    @Test
    fun inventoryPinnedNativeDispatchBinaryMetadata() = NativeConsoleBinaryDiagnostics.withInspector { inspector ->
        val direct = listOf(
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
        val methods = direct + comparison + factory
        val primaryTypes = (listOf(JdbcConsole::class.java) + direct.flatMap {
            listOf(it.declaringClass, it.returnType) + it.parameterTypes
        }).filter { it.name.startsWith("com.intellij.") }.toSet()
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
            val directSurface = method in direct
            println("ZMYBATIS_592_BINARY member=" + method.declaringClass.name + "." + method.name +
                " descriptor=$descriptor direct_surface=$directSurface annotations=" + annotations.sorted())
            if (directSurface) restricted(annotations).forEach { restrictions.add(method.name + ":" + it) }
        }
        for (field in fields) {
            val descriptor = MethodType.methodType(field.type).toMethodDescriptorString().removePrefix("()")
            val view = checkNotNull(inspector.inspect(field.declaringClass, field.declaringClass.name, true))
            val annotations = view.memberAnnotations(field.name, descriptor)
            println("ZMYBATIS_592_BINARY field=" + field.declaringClass.name + "." + field.name +
                " descriptor=$descriptor baseline_surface=true annotations=" + annotations.sorted())
        }
        println("ZMYBATIS_592_BINARY direct_restrictions=" + restrictions.sorted() +
            " vendor_support=unverified selection_parity=unverified search_path_parity=unverified")
        assertTrue("direct native surface has a prohibited or unstable API marker: $restrictions", restrictions.isEmpty())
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
            val approvedRange = approved.model.textRange
            val approvedStatements = approved.model.statements().toList().map { it.rangeOffset() to it.range() }
            val document = myFixture.editor.document
            val approvedRevision = document.modificationStamp
            val directEligible = approved.editor === myFixture.editor &&
                approvedRange == TextRange(0, sql.length) && approvedStatements.size == 1 &&
                document.text == sql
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
            println("ZMYBATIS_592_BINARY selection_case=$label direct_eligible=$directEligible " +
                "callbacks=" + selected.size + " same_model_range=$sameRange same_statement_ranges=$sameStatements")
            assertEquals("selection callback count for $label", 1, selected.size)
            assertTrue("wrapper model range differs for $label", sameRange)
            assertTrue("wrapper statement ranges differ for $label", sameStatements)
            assertSame("selection must retain approved document", document, myFixture.editor.document)
            assertEquals("selection must not mutate approved SQL", sql, document.text)
            assertEquals("selection must not change approved revision", approvedRevision, document.modificationStamp)
        }
        val multi = modelFor("SELECT 1; SELECT 2")
        assertNotNull("multi-statement negative control requires a parsed model", multi)
        assertTrue("multi-statement fixture must reject direct admission",
            requireNotNull(multi).model.statements().toList().size > 1)
        // Do not invoke chooseStatements for an ambiguous input.
        println("ZMYBATIS_592_BINARY selection_parity=bounded_generic_sql multi_statement_rejected=true " +
            "database_dialect_parity=unverified search_path_parity=unverified")
    }

    private fun modelFor(sql: String): JdbcConsoleProvider.Info? {
        val file = myFixture.configureByText("SelectionProbe.sql", sql)
        val editor = myFixture.editor as EditorEx
        editor.selectionModel.setSelection(0, sql.length)
        editor.caretModel.moveToOffset(0)
        PsiDocumentManager.getInstance(project).commitDocument(editor.document)
        return JdbcConsoleProvider.findScriptModelNoInject(project, file, editor,
            TextRange(0, editor.document.textLength), DatabaseSettings.getDefaultExecOption())
    }
}
