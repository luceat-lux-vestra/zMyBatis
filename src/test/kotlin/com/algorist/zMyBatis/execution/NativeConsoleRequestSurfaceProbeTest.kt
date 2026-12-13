package com.algorist.zMyBatis.execution

import com.intellij.database.console.JdbcConsole
import com.intellij.database.console.JdbcConsoleProvider
import com.intellij.database.datagrid.DataRequest
import java.lang.reflect.Method
import java.lang.reflect.Modifier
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

    private fun signature(method: Method): String =
        Modifier.toString(method.modifiers) + " " + method.declaringClass.name + "." + method.name +
            method.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name } +
            ":" + method.returnType.name +
            " annotations=" + method.declaredAnnotations.map { it.annotationClass.java.name }.sorted().joinToString(",")
}
