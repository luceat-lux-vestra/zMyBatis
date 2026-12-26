package com.algorist.zMyBatis

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualReleaseValidationSampleContractTest {

    private val root = repositoryRoot()
    private val sample = root.resolve("samples/manual-release-validation")

    @Test
    fun `manual release sample remains minimal native PostgreSQL MyBatis fixture`() {
        val pom = source("pom.xml")
        val fixture = source("scripts/fixture.sh")
        val initSql = source("db/init.sql")
        val readme = source("README.md")

        assertTrue(pom.contains("<artifactId>mybatis</artifactId>"))
        assertTrue(pom.contains("<groupId>org.mybatis</groupId>"))
        assertTrue(pom.contains("<maven.compiler.release>\${java.specification.version}</maven.compiler.release>"))
        assertFalse("manual sample must not become an unrelated Spring Boot app", pom.contains("spring-boot"))
        assertFalse("manual fixture must not require Compose", Files.exists(sample.resolve("compose.yaml")))
        assertFalse("manual fixture must not call Docker", Regex("""(?m)^\s*docker\b""").containsMatchIn(fixture))
        assertTrue(fixture.contains("https://api.azul.com/metadata/v1/zulu/packages/"))
        assertTrue(fixture.contains("support_term=lts&release_status=ga&availability_types=CA"))
        assertTrue(fixture.contains("java_version=\$lts&os=macos&arch=\$arch"))
        assertTrue(fixture.contains("https://www.postgresql.org/versions.json"))
        assertTrue(fixture.contains("postgresql@\$major"))
        assertFalse("PostgreSQL major must be resolved at setup", Regex("""postgresql@\d+""").containsMatchIn(fixture))
        assertTrue(fixture.contains("127.0.0.1"))
        assertTrue(fixture.contains("SHOW data_directory"))
        assertTrue(fixture.contains("db/init.sql"))
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS products"))
        assertTrue(initSql.contains("CREATE TABLE IF NOT EXISTS release_probe"))
        assertTrue(readme.contains("bash scripts/fixture.sh start"))
        assertTrue(readme.contains("bash scripts/fixture.sh stop"))
        assertTrue(readme.contains("bash scripts/fixture.sh reset"))
        assertTrue(readme.contains("This fixture is **not** a replacement for automated tests."))
        assertTrue(readme.contains("PreparedExecutionPlan"))
        assertTrue(readme.contains("NativeExecutionPlanMaterializer"))
        assertTrue(readme.contains("NativeConsoleSqlTextBackend"))
        assertTrue(readme.contains("native Database Tools result workflow"))
    }

    @Test
    fun `manual Java fixtures compile against the maintained MyBatis runtime`() {
        val javaFiles = Files.walk(sample.resolve("src/main/java")).use { paths ->
            paths.filter { path -> Files.isRegularFile(path) && path.toString().endsWith(".java") }
                .map(Path::toString)
                .sorted()
                .toList()
        }
        val output = Files.createTempDirectory("zmybatis-manual-sample-javac")
        try {
            val command = buildList {
                add(javacExecutable())
                add("-classpath")
                add(myBatisClasspathEntry().toString())
                add("-d")
                add(output.toString())
                addAll(javaFiles)
            }
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val diagnostics = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(
                "manual release Java fixtures must compile against the maintained MyBatis runtime: $diagnostics",
                0,
                process.waitFor(),
            )
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun `manual mapper fixtures are well formed XML without resolving external DTDs`() {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }

        Files.walk(sample.resolve("src/main/resources/mappers")).use { paths ->
            paths.filter { path -> Files.isRegularFile(path) && path.toString().endsWith(".xml") }
                .sorted()
                .forEach { path ->
                    Files.newInputStream(path).use { input ->
                        factory.newDocumentBuilder().parse(input)
                    }
                }
        }
    }

    @Test
    fun `acceptance inventory pins all families while human smoke stays minimal`() {
        val readme = source("README.md")
        val requiredIds = buildList {
            addAll((1..17).map { "M%02d".format(it) })
            addAll((1..7).map { "J%02d".format(it) })
            addAll((1..8).map { "U%02d".format(it) })
            addAll((1..7).map { "T%02d".format(it) })
            addAll((1..5).map { "R%02d".format(it) })
        }

        requiredIds.forEach { id ->
            assertTrue("manual release checklist must retain case $id", readme.contains(id))
        }

        assertTrue(readme.contains("#509 disposition:  RESOLVED / BLOCKED"))
        assertTrue(readme.contains("#510 disposition:  RESOLVED / BLOCKED"))
        assertTrue(readme.contains("They are not a mandatory maintainer-run checklist."))
        assertTrue(readme.contains("H01 install/settings/action: PASS / FAIL"))
        assertTrue(readme.contains("H02 native bound/unbound visual: PASS / FAIL"))
        assertTrue(readme.contains("H03 restart/target UX:      PASS / FAIL"))
        assertTrue(readme.contains("Human smoke:       GO / NO-GO"))
        assertTrue(readme.contains("DataGrip requires no separate manual smoke"))
        assertTrue(readme.contains("exact final P5 candidate ZIP"))
    }

    @Test
    fun `manual fixture encodes stock MyBatis materialization to native result routing`() {
        val readme = source("README.md")
        val xml = source("src/main/resources/mappers/XmlReleaseValidationMapper.xml")
        val product = source("src/main/resources/mappers/ProductMapper.xml")

        assertTrue(xml.contains("SELECT 7 AS result_value"))
        assertTrue(xml.contains("#{value,jdbcType=BIGINT}::BIGINT AS result_value"))
        assertTrue(xml.contains("<if test=\"value > 0\">"))
        assertTrue(xml.contains("<foreach collection=\"ids\" item=\"id\""))
        assertTrue(xml.contains("SELECT \${value} AS result_value"))
        assertTrue(xml.contains("databaseId=\"PostgreSQL\""))
        assertTrue(xml.contains("jdbcType=VARCHAR"))
        assertTrue(xml.contains("#{left,jdbcType=BIGINT}"))
        assertTrue(xml.contains("#{right,jdbcType=BIGINT}"))
        assertTrue(xml.contains("<set>"))
        assertTrue(xml.contains("<trim prefix=\"WHERE\" prefixOverrides=\"AND |OR \">"))
        assertTrue(xml.contains("#{name,jdbcType=VARCHAR}"))
        assertTrue(xml.contains("#{id,jdbcType=BIGINT}"))
        assertTrue(xml.contains("#{filter.tenantId,jdbcType=BIGINT}"))
        assertTrue(product.contains("<include refid=\"fixture.SharedFragments.productColumns\"/>"))
        assertTrue(product.contains("<sql id=\"localProductColumns\">"))
        assertTrue(product.contains("<include refid=\"localProductColumns\"/>"))

        assertTrue(readme.contains("M06 | `<foreach>` additional bindings"))
        assertTrue(readme.contains("materialize in exact order"))
        assertTrue(readme.contains("M09 | VARCHAR bound execution"))
        assertTrue(readme.contains("PostgreSQL-safe escaping"))
        assertTrue(readme.contains("M10 | two BIGINT bindings"))
        assertTrue(readme.contains("two ordered bindings materialize in exact order"))
        assertTrue(readme.contains("M15 | `<set>` + `<trim>` safe UPDATE"))
        assertTrue(readme.contains("mutation approval is mandatory"))
        assertTrue(readme.contains("M16 | nested Map property"))
        assertTrue(readme.contains("JSON Map editor"))
        assertTrue(readme.contains("M17 | same-namespace include"))
        assertTrue(readme.contains("M02 and M17 jointly cover cross-namespace and same-namespace include authority"))
        assertTrue(readme.contains("M10 is the manual representative for mapper-method multi-`@Param`"))
        assertTrue(readme.contains("M06 is the manual representative for"))
        assertTrue(readme.contains("Collection and"))
        assertTrue(readme.contains("array alias/wrapper behavior"))

        listOf(
            "one-binding envelope",
            "must **Execution Refused** before native execution",
            "unsupported VARCHAR binding",
            "unsupported two-BIGINT materialization",
        ).forEach { retired ->
            assertFalse(
                "manual PASS contract must not retain retired materializer-era authority: $retired",
                readme.contains(retired),
            )
        }
    }

    @Test
    fun `historical R01 to R05 reproductions are promoted to parity acceptance fixtures`() {
        val readme = source("README.md")
        val choose = source("src/main/resources/mappers/ParityChooseMapper.xml")
        val bind = source("src/main/resources/mappers/ParityBindMapper.xml")
        val resultMap = source("src/main/resources/mappers/ParityResultMapMapper.xml")
        val resultType = source("src/main/resources/mappers/ParityResultTypeMapper.xml")
        val parameterType = source("src/main/resources/mappers/ParityParameterTypeMapper.xml")

        assertTrue(choose.contains("namespace=\"fixture.ParityChooseMapper\""))
        assertTrue(choose.contains("<choose>"))
        assertTrue(choose.contains("R01: P5 parity acceptance case"))

        assertTrue(bind.contains("namespace=\"fixture.ParityBindMapper\""))
        assertTrue(bind.contains("<bind name=\"pattern\""))
        assertTrue(bind.contains("SELECT '\${pattern}' AS result_value"))
        assertTrue(bind.contains("R02: P5 parity acceptance case"))

        assertTrue(resultMap.contains("<resultMap"))
        assertTrue(resultMap.contains("resultMap=\"ProductResultMap\""))
        assertTrue(resultMap.contains("R03: P5 parity acceptance case"))

        assertTrue(resultType.contains("resultType=\"fixture.Product\""))
        assertTrue(resultType.contains("R04: P5 parity acceptance case"))

        assertTrue(parameterType.contains("parameterType=\"long\""))
        assertTrue(parameterType.contains("#{id,jdbcType=BIGINT}"))
        assertTrue(parameterType.contains("R05: P5 parity acceptance case"))

        assertTrue(readme.contains("ParityChooseMapper.chooseParity"))
        assertTrue(readme.contains("ParityBindMapper.bindParity"))
        assertTrue(readme.contains("ParityResultMapMapper.findAllWithResultMap"))
        assertTrue(readme.contains("ParityResultTypeMapper.findAllWithResultType"))
        assertTrue(readme.contains("ParityParameterTypeMapper.findByIdWithParameterType"))

        val pendingPaths = listOf(
            "PendingChooseMapper.java",
            "PendingBindMapper.java",
            "PendingResultMapMapper.java",
            "PendingResultTypeMapper.java",
            "PendingParameterTypeMapper.java",
            "PendingChooseMapper.xml",
            "PendingBindMapper.xml",
            "PendingResultMapMapper.xml",
            "PendingResultTypeMapper.xml",
            "PendingParameterTypeMapper.xml",
        )
        Files.walk(sample).use { paths ->
            val names = paths.filter { path -> Files.isRegularFile(path) }
                .map { it.fileName.toString() }
                .toList()
                .toSet()
            pendingPaths.forEach { pending ->
                assertFalse("promoted parity fixture must not retain pending name: $pending", pending in names)
            }
        }
    }

    @Test
    fun `manual Product fixture pins both cross and same namespace include authority`() {
        val mapper = source("src/main/java/fixture/ProductMapper.java")
        val xml = source("src/main/resources/mappers/ProductMapper.xml")
        val readme = source("README.md")

        assertTrue(mapper.contains("List<Product> findAllProductsLocalInclude()"))
        assertTrue(xml.contains("<include refid=\"fixture.SharedFragments.productColumns\"/>"))
        assertTrue(xml.contains("<sql id=\"localProductColumns\">"))
        assertTrue(xml.contains("<include refid=\"localProductColumns\"/>"))
        assertTrue(readme.contains("M02 and M17 jointly cover cross-namespace and same-namespace include authority"))
    }

    @Test
    fun `manual mapper method fixture pins set trim multi-param and nested map caller shapes`() {
        val mapper = source("src/main/java/fixture/XmlReleaseValidationMapper.java")
        val xml = source("src/main/resources/mappers/XmlReleaseValidationMapper.xml")
        val readme = source("README.md")

        assertTrue(mapper.contains("int setTrimNoop(@Param(\"name\") String name, @Param(\"id\") Long id)"))
        assertTrue(mapper.contains("Long nestedMapEcho(@Param(\"filter\") Map<String, Object> filter)"))
        assertTrue(mapper.contains("import java.util.Map;"))

        assertTrue(xml.contains("<update id=\"setTrimNoop\">"))
        assertTrue(xml.contains("<set>"))
        assertTrue(xml.contains("<trim prefix=\"WHERE\" prefixOverrides=\"AND |OR \">"))
        assertTrue(xml.contains("AND FALSE"))
        assertTrue(xml.contains("<select id=\"nestedMapEcho\">"))
        assertTrue(xml.contains("#{filter.tenantId,jdbcType=BIGINT}"))

        assertTrue(readme.contains("P2 lower-layer parity separately owns equivalent Collection and"))
        assertTrue(readme.contains("array alias/wrapper behavior"))
    }

    @Test
    fun `manual Java fixtures cover direct annotations and explicit provider refusal`() {
        val direct = source("src/main/java/fixture/AnnotationReleaseValidationMapper.java")
        val provider = source("src/main/java/fixture/ProviderReleaseValidationMapper.java")

        assertTrue(direct.contains("@Select(\"SELECT 7 AS result_value\")"))
        assertTrue(
            direct.contains("@Select(\"SELECT #{value,jdbcType=BIGINT}::BIGINT AS result_value\")"),
        )
        assertTrue(direct.contains("@Select(\"SELECT \${value} AS result_value\")"))
        assertTrue(direct.contains("@Insert("))
        assertTrue(direct.contains("@Update("))
        assertTrue(direct.contains("@Delete("))
        assertTrue(provider.contains("@SelectProvider"))

        val readme = source("README.md")
        assertTrue(readme.contains("J02 | bound `@Select` BIGINT"))
        assertTrue(readme.contains("exact materialized preview + native result"))
        assertTrue(readme.contains("J07 | `@SelectProvider`"))
        assertTrue(readme.contains("typed provider-not-supported refusal"))
    }

    private fun javacExecutable(): String {
        val executable = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "javac.exe"
        } else {
            "javac"
        }
        val javaHome = System.getenv("JAVA_HOME")
            ?.takeIf { it.isNotBlank() }
            ?.let(Path::of)
        val javaHomeJavac = javaHome?.resolve("bin")?.resolve(executable)
        return javaHomeJavac
            ?.takeIf(Files::isRegularFile)
            ?.toString()
            ?: executable
    }

    private fun myBatisClasspathEntry(): Path {
        val type = Class.forName("org.apache.ibatis.annotations.Select")
        val resourcePath = type.name.replace('.', '/') + ".class"
        val resource = requireNotNull(type.getResource("/$resourcePath")) {
            "MyBatis class resource is unavailable"
        }
        return when (resource.protocol) {
            "jar" -> {
                val external = resource.toExternalForm()
                val separator = external.indexOf("!/")
                require(separator > "jar:".length) { "invalid MyBatis jar resource: $resource" }
                Path.of(URI.create(external.substring("jar:".length, separator)))
            }
            "file" -> {
                var root = Path.of(resource.toURI())
                repeat(resourcePath.split('/').size) {
                    root = requireNotNull(root.parent) {
                        "invalid MyBatis class resource root: $resource"
                    }
                }
                root
            }
            else -> error("unsupported MyBatis class resource protocol: $resource")
        }
    }

    private fun source(relativePath: String): String =
        Files.readString(sample.resolve(relativePath))

    private fun repositoryRoot(): Path {
        var current = Path.of("").toAbsolutePath().normalize()
        while (true) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
                return current
            }
            current = current.parent ?: error("Repository root not found")
        }
    }
}
