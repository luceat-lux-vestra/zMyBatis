package com.algorist.zMyBatis.execution

import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.datagrid.DataRequest
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.spi.ToolProvider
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
        assertTrue("provider dispatch body must be observable", "doRunQueryInConsole" in providerBodies)
        assertTrue("observed dispatch lambda must be inventoried",
            providerBodies.any { it.startsWith("lambda" + '$' + "doRunQueryInConsole" + '$') })
        assertTrue("candidate native execution body must be observable",
            reportCallEdges(console, consoleMethods).contains("executeQueries"))
        println("ZMYBATIS_592_API call_edges_only=true")
    }

    private fun reportCallEdges(type: Class<*>, selected: Set<String>): Set<String> {
        val javap = ToolProvider.findFirst("javap").orElseThrow {
            IllegalStateException("full test JDK must provide javap")
        }
        val resource = "/" + type.name.replace('.', '/') + ".class"
        val file = Files.createTempFile("zmybatis-native-api-", ".class")
        val output = StringWriter()
        try {
            checkNotNull(type.getResourceAsStream(resource)) { "SDK class resource missing: ${type.name}" }.use { stream ->
                Files.copy(stream, file, StandardCopyOption.REPLACE_EXISTING)
            }
            val result = PrintWriter(output).use { stdout ->
                PrintWriter(StringWriter()).use { stderr ->
                    javap.run(stdout, stderr, "-p", "-c", file.toString())
                }
            }
            assertEquals("javap must read exact SDK class ${type.name}", 0, result)
        } finally {
            Files.deleteIfExists(file)
        }

        val observed = mutableSetOf<String>()
        val edge = Regex("""^\s+\d+:\s+(invoke\w+|getfield|getstatic|putfield|putstatic)\b.*""")
        var active = false
        var name = ""
        for (line in output.toString().lineSequence()) {
            if (line.startsWith("  ") && !line.startsWith("   ") && line.endsWith(";") && '(' in line) {
                name = line.substringBefore('(').substringAfterLast(' ')
                active = name in selected || selected.any { name.startsWith("lambda" + '$' + it + '$') }
                if (active) {
                    observed.add(name)
                    println("ZMYBATIS_592_API call_body=${type.name}.${line.trim()}")
                }
            } else if (active && edge.matches(line)) {
                println("ZMYBATIS_592_API call_edge=${type.simpleName}.$name ${line.trim()}")
            }
        }
        return observed
    }

    private fun signature(method: Method): String =
        Modifier.toString(method.modifiers) + " " + method.declaringClass.name + "." + method.name +
            method.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name } +
            ":" + method.returnType.name +
            " annotations=" + method.declaredAnnotations.map { it.annotationClass.java.name }.sorted().joinToString(",")
}
