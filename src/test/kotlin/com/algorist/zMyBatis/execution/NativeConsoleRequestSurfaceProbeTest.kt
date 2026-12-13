package com.algorist.zMyBatis.execution

import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.datagrid.DataRequest
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #592 diagnostic only: characterize the actual compiled Database Tools API.
 * No invocation, private access, SQL, data source, or production reflection.
 * Public JVM visibility alone does not establish supported semantics.
 */
class NativeConsoleRequestSurfaceProbeTest {
    @Test
    fun `inventory native console request surface signatures`() {
        val provider = JdbcConsoleProvider::class.java
        val console = JdbcConsole::class.java
        val busMethods = console.methods.filter { it.name == "getMessageBus" && it.parameterCount == 0 }
        val busTypes = busMethods.map { it.returnType }.distinct()
        val producerMethods = busTypes.flatMap { type ->
            type.methods.filter { it.name == "getDataProducer" && it.parameterCount == 0 }
        }
        val scriptTypes = provider.methods.filter { it.name == "findScriptModelNoInject" }
            .map { it.returnType }.distinct()
        val roots = listOf(provider, console, DataRequest::class.java, DataRequest.QueryRequest::class.java) +
            busTypes + producerMethods.map { it.returnType } + scriptTypes

        // Candidate names only: report absence without pretending a factory exists.
        val candidates = listOf(
            "com.intellij.database.console.ConsoleDataRequest",
            "com.intellij.database.datagrid.ConsoleDataRequest",
            "com.intellij.database.console.JdbcConsoleBase",
        ).mapNotNull { name ->
            try {
                Class.forName(name, false, console.classLoader)
            } catch (_: ClassNotFoundException) {
                println("ZMYBATIS_592_API absent=$name")
                null
            }
        }
        val names = Regex("(?i).*(request|execute|runquery|scriptmodel|statement|history|result|cancel|producer|messagebus|session|dispatch|save).*")
        (roots + candidates).distinct().sortedBy { it.name }.forEach { type ->
            println("ZMYBATIS_592_API type=${type.name} modifiers=${Modifier.toString(type.modifiers)}")
            type.methods.filter { method -> names.matches(method.name) && !method.isSynthetic && !method.isBridge }
                .distinctBy { signature(it) }.sortedBy { signature(it) }.forEach { method ->
                    println("ZMYBATIS_592_API method=${signature(method)}")
                }
        }
        assertTrue("message bus must be observable", busTypes.isNotEmpty())
        assertTrue("data producer must be observable", producerMethods.isNotEmpty())
        assertTrue("current native script model factory must be observable", scriptTypes.isNotEmpty())
        assertTrue("current native execution entry point must be observable",
            provider.methods.any { it.name == "doRunQueryInConsole" })
        println("ZMYBATIS_592_API inventory_only=true bus_types=${busTypes.size} producer_types=${producerMethods.map { it.returnType }.distinct().size}")
    }

    @Test
    fun `inventory native execution wrapper and candidate call edges`() {
        val provider = JdbcConsoleProvider::class.java
        val console = JdbcConsole::class.java
        val infoTypes = provider.methods.filter { it.name == "findScriptModelNoInject" }
            .map { it.returnType }.distinct()
        assertTrue("provider Info type must be observable", infoTypes.isNotEmpty())
        for (type in infoTypes) {
            type.declaredFields.sortedBy { it.name }.forEach { field ->
                println("ZMYBATIS_592_API info_field=${Modifier.toString(field.modifiers)} ${field.name}:${field.genericType.typeName}")
            }
            type.methods.filter { it.declaringClass == type }.sortedBy { it.toGenericString() }.forEach { method ->
                println("ZMYBATIS_592_API info_method=${method.toGenericString()}")
            }
        }
        provider.methods.filter { it.name == "chooseStatements" }.forEach { method ->
            println("ZMYBATIS_592_API selection_signature=${method.toGenericString()}")
        }
        // Inspect only call/field edges of the exact SDK class resources with
        // the standard JDK disassembler. Never load/invoke private methods,
        // publish class bytes, or introduce production bytecode/reflection access.
        val providerMethods = setOf("doRunQueryInConsole", "chooseStatements")
        val consoleMethods = setOf("beforeExecuteQueries", "executeQueries", "beforeExecuteRange")
        val providerBodies = reportCallEdges(provider, providerMethods)
        assertTrue("provider dispatch body must be observable", providerBodies.any { it.name == "doRunQueryInConsole" })
        assertTrue("observed dispatch lambda must be inventoried",
            providerBodies.any { it.name.startsWith("lambda" + '$' + "doRunQueryInConsole" + '$') })
        assertTrue("candidate native execution body must be observable",
            reportCallEdges(console, consoleMethods).any { it.name == "executeQueries" })
        println("ZMYBATIS_592_API call_edges_only=true")
    }

    private data class CallBody(val name: String, val header: String, val edges: MutableList<String>)

    private fun reportCallEdges(type: Class<*>, selected: Set<String>): List<CallBody> {
        // IDE tests may run on a stripped JBR without jdk.jdeps. Use the
        // explicitly supplied Gradle build JDK, not arbitrary PATH tools.
        val javaHome = Path.of(checkNotNull(System.getProperty("zmybatis.diagnostic.buildJavaHome")))
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "javap.exe" else "javap"
        val javap = javaHome.resolve("bin").resolve(executable)
        check(Files.isRegularFile(javap) && Files.isExecutable(javap)) {
            "Gradle build JDK must supply executable javap"
        }
        val work = Files.createTempDirectory("zmybatis-native-api-")
        val file = work.resolve("sdk.class")
        val output = work.resolve("stdout.txt")
        val errors = work.resolve("stderr.txt")
        val resource = "/" + type.name.replace('.', '/') + ".class"
        var primary: Throwable? = null
        try {
            checkNotNull(type.getResourceAsStream(resource)) { "SDK class resource missing: ${type.name}" }.use { stream ->
                Files.copy(stream, file, StandardCopyOption.REPLACE_EXISTING)
            }
            val process = ProcessBuilder(javap.toString(), "-p", "-c", file.toString())
                .redirectOutput(output.toFile())
                .redirectError(errors.toFile())
                .start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS)) { "javap timed out for ${type.name}" }
                val detail = Files.readString(errors).replace(work.toString(), "<temp>").take(1200)
                assertEquals("javap failed for ${type.name}: $detail", 0, process.exitValue())
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            val bodies = parseCallBodies(Files.readString(output), selected)
            for (body in bodies) {
                println("ZMYBATIS_592_API call_body=${type.name}.${body.header}")
                body.edges.forEach { edge ->
                    println("ZMYBATIS_592_API call_edge=${type.simpleName}.${body.header} $edge")
                }
            }
            return bodies
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            for (entry in listOf(errors, output, file, work)) {
                try {
                    Files.deleteIfExists(entry)
                } catch (cleanup: Exception) {
                    if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    private fun parseCallBodies(output: String, selected: Set<String>): List<CallBody> {
        val bodies = mutableListOf<CallBody>()
        val edge = Regex("""^\s+\d+:\s+(invoke\w+|getfield|getstatic|putfield|putstatic)\b.*""")
        var active: CallBody? = null
        for (line in output.lineSequence()) {
            if (line.startsWith("  ") && !line.startsWith("   ") && line.endsWith(";")) {
                // Every member header ends the previous body, including
                // fields and static {}; which are intentionally not selected.
                val header = line.trim().removeSuffix(";")
                val name = header.substringBefore('(').substringAfterLast(' ')
                active = if ('(' in header && (name in selected ||
                        selected.any { name.startsWith("lambda" + '$' + it + '$') })) {
                    CallBody(name, header, mutableListOf<String>()).also { bodies.add(it) }
                } else null
            } else if (edge.matches(line)) {
                // Each overload keeps its full signature.
                active?.edges?.add(line.trim())
            }
        }
        return bodies
    }

    @Test
    fun `call edge parser distinguishes overloads and excludes initializer`() {
        val sample = """
            |  public void executeQueries(int);
            |    Code:
            |       0: invokestatic #1 // Method first:()V
            |  public void executeQueries(java.lang.String);
            |    Code:
            |       0: invokestatic #2 // Method second:()V
            |  static {};
            |    Code:
            |       0: invokestatic #3 // Method initializer:()V
        """.trimMargin()
        val bodies = parseCallBodies(sample, setOf("executeQueries"))
        assertEquals(listOf("public void executeQueries(int)", "public void executeQueries(java.lang.String)"),
            bodies.map { it.header })
        assertEquals(listOf("0: invokestatic #1 // Method first:()V"), bodies[0].edges)
        assertEquals(listOf("0: invokestatic #2 // Method second:()V"), bodies[1].edges)
    }

    private fun signature(method: Method): String =
        Modifier.toString(method.modifiers) + " " + method.declaringClass.name + "." + method.name +
            method.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name } +
            ":" + method.returnType.name +
            " annotations=" + method.declaredAnnotations.map { it.annotationClass.java.name }.sorted().joinToString(",")
}
