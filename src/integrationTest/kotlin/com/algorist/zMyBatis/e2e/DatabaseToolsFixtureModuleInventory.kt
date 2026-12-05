package com.algorist.zMyBatis.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.transport.Ref
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

// Temporary #582 diagnostic. Unlike the transformed platform test JVM, this
// queries the actual Starter process and its installed Database Tools plugin.
// See JetBrains CheckClassLoadingAction and Driver Invoker.getClassLoader.
@Remote("com.intellij.ide.plugins.PluginManagerCore")
internal interface InventoryPluginManager {
    fun getPlugin(id: PluginIdRemote): InventoryMainDescriptor?
}

@Remote("com.intellij.ide.plugins.PluginMainDescriptor")
internal interface InventoryMainDescriptor {
    fun getPluginPath(): InventoryPath
    fun getPluginClassLoader(): InventoryClassLoader?
    fun getOwnClassPath(): List<InventoryPath>?
    fun getContentModules(): List<InventoryModuleDescriptor>
}

@Remote("com.intellij.ide.plugins.ContentModuleDescriptor")
internal interface InventoryModuleDescriptor {
    fun getModuleNameString(): String
    fun getDescriptorPath(): String
    fun getOwnClassPath(): List<InventoryPath>?
    fun getPluginClassLoader(): InventoryClassLoader?
}

@Remote("java.nio.file.Path")
internal interface InventoryPath {
    override fun toString(): String
}

@Remote("java.lang.ClassLoader")
internal interface InventoryClassLoader {
    fun getResource(name: String): Ref?
    fun loadClass(name: String): InventoryClass
}

@Remote("java.lang.Class")
internal interface InventoryClass {
    fun getName(): String
    fun getClassLoader(): InventoryClassLoader?
}

@Remote("com.intellij.ide.plugins.cl.PluginAwareClassLoader")
internal interface InventoryPluginClassLoader {
    fun getPluginId(): InventoryPluginId
    fun getModuleId(): String?
}

@Remote("com.intellij.openapi.extensions.PluginId")
internal interface InventoryPluginId {
    fun getIdString(): String
}

private data class InventoryModule(
    val remoteId: String,
    val classPath: Set<Path>,
    val loader: InventoryClassLoader?,
)

private const val DATABASE_PLUGIN_ID = "com.intellij.database"

internal fun Driver.reportDatabaseToolsFixtureModuleInventory() = withContext {
    val pluginId = utility(PluginIdRemote::class).getId(DATABASE_PLUGIN_ID)
    val plugin = checkNotNull(utility(InventoryPluginManager::class).getPlugin(pluginId)) {
        "Database Tools plugin descriptor must exist in the actual Starter host"
    }
    val pluginPath = Path.of(plugin.getPluginPath().toString()).toAbsolutePath().normalize()
    check(Files.isDirectory(pluginPath)) {
        "Actual Starter Database Tools plugin directory must be locally readable: $pluginPath"
    }

    fun paths(entries: List<InventoryPath>?): Set<Path> =
        entries.orEmpty().map { Path.of(it.toString()).toAbsolutePath().normalize() }.toSet()

    val modules = buildList {
        add(InventoryModule(DATABASE_PLUGIN_ID, paths(plugin.getOwnClassPath()), plugin.getPluginClassLoader()))
        for (descriptor in plugin.getContentModules()) {
            val remoteId = "$DATABASE_PLUGIN_ID/${descriptor.getModuleNameString()}"
            val classPath = paths(descriptor.getOwnClassPath())
            val loader = descriptor.getPluginClassLoader()
            println(
                "ZMYBATIS_FIXTURE_MODULE_DESCRIPTOR id=$remoteId " +
                    "descriptor=${descriptor.getDescriptorPath()} loaded=${loader != null} " +
                    "jars=${classPath.joinToString(",") { it.fileName.toString() }}",
            )
            add(InventoryModule(remoteId, classPath, loader))
        }
    }
    println("ZMYBATIS_FIXTURE_MODULE_HOST build=${getProductVersion()} plugin=$pluginPath modules=${modules.size}")
    val names = listOf(
        "com.intellij.database.dataSource.DatabaseDriverManager",
        "com.intellij.database.dataSource.DatabaseDriver",
        "com.intellij.database.dataSource.DatabaseDriverImpl",
        "com.intellij.database.dataSource.LocalDataSourceManager",
        "com.intellij.database.dataSource.LocalDataSource",
        "com.intellij.database.psi.DbPsiFacade",
        "com.intellij.database.psi.DbDataSource",
        "com.intellij.database.util.LoaderContext",
        "com.intellij.database.util.DataSourceUtilKt",
        "com.intellij.database.dataSource.SyncQueue\$SyncResult",
        "com.intellij.database.util.DasUtil",
        "com.intellij.database.model.DasNamespace",
        "com.intellij.database.Dbms",
        "com.intellij.database.util.TreePattern",
        "com.intellij.database.util.TreePatternUtils",
        "com.intellij.database.introspection.DBIntrospectionConsts",
        "com.intellij.database.dataSource.SchemaControl",
        "com.intellij.database.introspection.DBIntrospectionFeatures",
        "com.intellij.database.model.properties.Level",
        "com.intellij.util.containers.JBIterable",
    )
    val entries = names.associateWith { it.replace('.', '/') + ".class" }
    val jars = Files.walk(pluginPath).use { files ->
        files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
            .sorted().toList()
    }
    val hits = names.associateWith { mutableListOf<Path>() }
    for (jarPath in jars) {
        JarFile(jarPath.toFile()).use { jar ->
            for ((name, entry) in entries) {
                if (jar.getJarEntry(entry) != null) {
                    hits.getValue(name).add(jarPath)
                }
            }
        }
    }

    val unresolved = mutableListOf<String>()
    for ((name, entry) in entries) {
        val classJars = hits.getValue(name)
        val declared = modules.filter { module -> module.classPath.any { it in classJars } }
        println(
            "ZMYBATIS_FIXTURE_MODULE_JAR class=$name " +
                "jars=${classJars.joinToString(",") { pluginPath.relativize(it).toString() }} " +
                "declared=${declared.joinToString(",") { it.remoteId }}",
        )
        // Prefer exact declared classpath hits. For embedded/shared/platform
        // classes use actual resource visibility in the loaded module graph.
        // Resource discovery alone is not evidence of successful class loading.
        val visible = (declared + modules).distinctBy { it.remoteId }
            .filter { it.loader != null }
            .firstOrNull { module -> module.loader?.getResource(entry) != null }
        if (visible == null) {
            println("ZMYBATIS_FIXTURE_MODULE class=$name status=NO_VISIBLE_RESOURCE")
            unresolved += name
            continue
        }
        try {
            val type = checkNotNull(visible.loader).loadClass(name)
            check(type.getName() == name)
            val classLoader = type.getClassLoader()
            val owner = if (classLoader == null) {
                "bootstrap"
            } else {
                // Only use plugin-loader metadata for Database Tools class entries;
                // JBIterable is platform code and has no Database Tools owner.
                if (name.startsWith("com.intellij.database.")) {
                    val actual = cast(classLoader, InventoryPluginClassLoader::class)
                    listOfNotNull(actual.getPluginId().getIdString(), actual.getModuleId()).joinToString("/")
                } else {
                    "platform"
                }
            }
            println("ZMYBATIS_FIXTURE_MODULE class=$name owner=$owner loadableVia=${visible.remoteId} status=LOADED")
        } catch (error: Exception) {
            println(
                "ZMYBATIS_FIXTURE_MODULE class=$name loadableVia=${visible.remoteId} " +
                    "status=LOAD_FAILED error=${error.javaClass.name} message=${error.message}",
            )
            unresolved += name
        }
    }
    println("ZMYBATIS_FIXTURE_MODULE_SUMMARY classes=${names.size} unresolved=${unresolved.joinToString(",").ifEmpty { "none" }}")
}
