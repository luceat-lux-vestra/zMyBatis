package com.algorist.zMyBatis.execution

import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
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
 * #592 diagnostic only. Inspect exact SDK class resources with the build JDK.
 * No private invocation, production reflection, query execution or user data.
 * Absence of a restriction is not a vendor maintenance/support promise.
 */
class NativeConsoleBinaryAdmissionProbeTest {
    private data class Member(val name: String, val descriptor: String, val lines: List<String>)

    private class BinaryView(output: String) {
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

        private fun annotations(block: List<String>): Set<String> = buildSet {
            val attribute = Regex("""^\s*Runtime(?:Visible|Invisible)(?:Type|Parameter)?Annotations:\s*$""")
            val entry = Regex("""^\s*\d+:\s+#(\d+)\(.*$""")
            var indentation: Int? = null
            for (line in block) {
                if (attribute.matches(line)) {
                    indentation = line.indexOfFirst { !it.isWhitespace() }
                    continue
                }
                val active = indentation ?: continue
                if (line.isNotBlank() && line.indexOfFirst { !it.isWhitespace() } <= active) {
                    indentation = null
                    continue
                }
                val match = entry.matchEntire(line) ?: continue
                val descriptor = checkNotNull(utf8[match.groupValues[1]]) { "missing annotation descriptor" }
                check(descriptor.startsWith("L") && descriptor.endsWith(";")) { "invalid annotation descriptor" }
                add(descriptor.removePrefix("L").removeSuffix(";").replace('/', '.'))
            }
        }

        fun classAnnotations(): Set<String> = annotations(lines.subList(end + 1, lines.size))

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

        fun memberAnnotations(name: String, descriptor: String): Set<String> {
            val member = members().singleOrNull { it.name == name && it.descriptor == descriptor }
                ?: error("exact binary member missing: $name $descriptor")
            return annotations(member.lines)
        }
    }

    private class Inspector(private val work: Path) {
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

    private fun <T> withInspector(body: (Inspector) -> T): T {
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

    private fun methodDescriptor(method: Method): String =
        MethodType.methodType(method.returnType, method.parameterTypes.toList()).toMethodDescriptorString()

    private fun exactMethod(owner: Class<*>, name: String, vararg parameters: String): Method =
        owner.methods.single { it.name == name && it.parameterTypes.map { parameter -> parameter.name } == parameters.toList() }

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
    fun inventoryPinnedNativeDispatchBinaryMetadata() = withInspector { inspector ->
        val direct = listOf(
            exactMethod(JdbcConsole::class.java, "beforeExecuteQueries", "com.intellij.database.script.ScriptModel"),
            exactMethod(JdbcConsole::class.java, "executeQueries", "com.intellij.openapi.editor.Editor",
                "com.intellij.database.script.ScriptModel", "com.intellij.database.settings.DatabaseSettings" + '$' + "ExecOption"),
        )
        val comparison = listOf(
            exactMethod(JdbcConsoleProvider::class.java, "doRunQueryInConsole", "com.intellij.database.console.JdbcConsole",
                "com.intellij.database.console.JdbcConsoleProvider" + '$' + "Info"),
            exactMethod(JdbcConsoleProvider::class.java, "chooseStatements", "com.intellij.database.console.JdbcConsoleProvider" + '$' + "Info",
                "java.lang.String", "boolean", "com.intellij.util.Consumer"),
        )
        val factory = exactMethod(JdbcConsoleProvider::class.java, "findScriptModelNoInject",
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
            val descriptor = methodDescriptor(method)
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

    @Retention(AnnotationRetention.BINARY)
    @Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.VALUE_PARAMETER)
    private annotation class HiddenMarker

    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.FUNCTION)
    private annotation class VisibleMarker

    @HiddenMarker
    private class Control {
        @HiddenMarker
        @VisibleMarker
        fun dispatch(@HiddenMarker value: String): String = value
        fun dispatch(value: Int): Int = value
    }

    @Test
    fun detectsClassRetentionAndDoesNotConfuseOverloads() = withInspector { inspector ->
        val type = Control::class.java
        val view = checkNotNull(inspector.inspect(type, type.name, true))
        val hidden = HiddenMarker::class.java.name
        val visible = VisibleMarker::class.java.name
        assertTrue(hidden in view.classAnnotations())
        val text = type.getDeclaredMethod("dispatch", String::class.java)
        val number = type.getDeclaredMethod("dispatch", Int::class.javaPrimitiveType!!)
        assertFalse(text.declaredAnnotations.any { it.annotationClass.java.name == hidden })
        val textAnnotations = view.memberAnnotations(text.name, methodDescriptor(text))
        assertTrue(hidden in textAnnotations)
        assertTrue(visible in textAnnotations)
        val numberAnnotations = view.memberAnnotations(number.name, methodDescriptor(number))
        assertFalse(hidden in numberAnnotations)
        assertFalse(visible in numberAnnotations)
        assertEquals(emptySet<String>(), restricted(numberAnnotations))
        println("ZMYBATIS_592_BINARY parser_control=verified class_retention=true exact_overload=true")
    }
}
