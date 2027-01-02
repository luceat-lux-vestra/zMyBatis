package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.input.ExecutionInputOrigin
import com.algorist.zMyBatis.core.input.InputCodec
import com.algorist.zMyBatis.core.input.InputCodecFailureKind
import com.algorist.zMyBatis.core.input.InputDecodeResult
import com.algorist.zMyBatis.core.input.InputEnvironment
import com.algorist.zMyBatis.core.input.InputEnvironmentResult
import com.algorist.zMyBatis.core.input.InputScalarType
import com.algorist.zMyBatis.core.input.InputShape
import com.algorist.zMyBatis.core.input.InputValue
import com.algorist.zMyBatis.core.input.ProvidedInput
import com.algorist.zMyBatis.core.preparation.MyBatisPreparationRequest
import com.algorist.zMyBatis.core.preparation.PreparationFailureKind
import com.algorist.zMyBatis.core.preparation.PreparationRequestResult
import com.algorist.zMyBatis.core.preparation.PreparationResult
import com.algorist.zMyBatis.core.preparation.XmlMapperPreparationSource
import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceRevision
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.mybatis.MyBatisInvocationContractFactory
import com.algorist.zMyBatis.mybatis.XmlMapperPreparationEngine
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.fixtures.TempDirTestFixture
import com.intellij.util.PathUtil
import org.apache.ibatis.annotations.Param
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

private const val ORDER_MAPPER_PATH = "fixture/OrderMapper.java"
private const val PROP_NAME = "name"
private const val DAY_MONDAY = "MONDAY"
private const val ORDER_MAPPER_CLASS = "fixture.OrderMapper"

class XmlMapperMethodCaptureAdapterProjectFixtureTest : LightJavaCodeInsightFixtureTestCase() {
    override fun getProjectDescriptor() = JAVA_21

    override fun setUp() {
        super.setUp()
        val tempRoot = myFixture.tempDirFixture.getFile("")
            ?: throw AssertionError("physical temp fixture root must exist")
        PsiTestUtil.addContentRoot(module, tempRoot)
        PsiTestUtil.addSourceRoot(module, tempRoot)

        val myBatisJar = File(PathUtil.getJarPathForClass(Param::class.java))
        VfsRootAccess.allowRootAccess(testRootDisposable, myBatisJar.absolutePath)
        PsiTestUtil.addLibrary(module, "mybatis-3.6.0", myBatisJar.parent, myBatisJar.name)
    }

    override fun getTempDirFixture(): TempDirTestFixture =
        IdeaTestFixtureFactory.getFixtureFactory().createTempDirTestFixture()

    fun testSavedInterfaceCapturePreservesExactMethodAndParameterMetadata() {
        myFixture.addFileToProject(
            "fixture/UserMapper.java",
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;

            interface UserMapper {
                Object find(@Param("userId") int id, String name);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val capture = captured(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.UserMapper", "find"),
            ),
        )

        assertEquals("fixture.UserMapper", capture.statementId.namespace)
        assertEquals("find", capture.statementId.statementId)
        assertTrue(capture.mapperSource.content.contains("interface UserMapper"))
        assertEquals(2, capture.parameters.size)
        assertEquals("id", capture.parameters[0].sourceName)
        assertEquals("int", capture.parameters[0].typeIdentity.value)
        assertEquals("userId", capture.parameters[0].myBatisParamAlias)
        assertEquals(PROP_NAME, capture.parameters[1].sourceName)
        assertEquals("java.lang.String", capture.parameters[1].typeIdentity.value)
        assertNull(capture.parameters[1].myBatisParamAlias)

        val methodText = capture.mapperSource.content.substring(
            capture.methodSourceRange.startOffset,
            capture.methodSourceRange.endOffsetExclusive,
        )
        assertEquals(
            "Object find(@Param(\"userId\") int id, String name);",
            methodText.trim(),
        )
    }

    fun testUnsavedLoadedDocumentIsAuthoritativeWithoutSavingJavaMapper() {
        val savedAlias = "savedId"
        val draftAlias = "draftId"
        val file = myFixture.addFileToProject(
            "fixture/UnsavedMapper.java",
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;

            interface UnsavedMapper {
                Object find(@Param("$savedAlias") int id);
            }
            """.trimIndent(),
        )
        val virtualFile = file.virtualFile
        val backingPath = Path.of(virtualFile.path)
        myFixture.configureFromExistingVirtualFile(virtualFile)

        val document = myFixture.editor.document
        val aliasOffset = document.text.indexOf(savedAlias)
        assertTrue(aliasOffset >= 0)
        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(aliasOffset, aliasOffset + savedAlias.length, draftAlias)
        }

        val documentManager = PsiDocumentManager.getInstance(project)
        val fileDocumentManager = FileDocumentManager.getInstance()
        assertFalse(documentManager.isCommitted(document))
        assertTrue(fileDocumentManager.isDocumentUnsaved(document))
        assertTrue(Files.readString(backingPath).contains(savedAlias))

        val capture = captured(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.UnsavedMapper", "find"),
            ),
        )

        assertEquals(draftAlias, capture.parameters.single().myBatisParamAlias)
        assertTrue(capture.mapperSource.content.contains(draftAlias))
        assertTrue(documentManager.isCommitted(document))
        assertTrue(fileDocumentManager.isDocumentUnsaved(document))
        assertTrue(Files.readString(backingPath).contains(savedAlias))
        assertFalse(Files.readString(backingPath).contains(draftAlias))
    }

    fun testOverloadedSameNameMethodsFailAmbiguousInsteadOfChoosingOne() {
        myFixture.addFileToProject(
            "fixture/OverloadedMapper.java",
            """
            package fixture;

            interface OverloadedMapper {
                Object find(int id);
                Object find(String id);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.OverloadedMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.AMBIGUOUS_METHOD,
        )
    }

    fun testInheritedOnlyMethodDoesNotBecomeNamespaceAuthority() {
        myFixture.addFileToProject(
            "fixture/BaseMapper.java",
            """
            package fixture;

            interface BaseMapper {
                Object find(int id);
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "fixture/ChildMapper.java",
            """
            package fixture;

            interface ChildMapper extends BaseMapper {
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.ChildMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.MISSING_METHOD,
        )
    }

    fun testClassNamespaceAndDefaultMethodFailUnsupported() {
        myFixture.addFileToProject(
            "fixture/ClassMapper.java",
            """
            package fixture;

            class ClassMapper {
                Object find(int id) { return null; }
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "fixture/DefaultMapper.java",
            """
            package fixture;

            interface DefaultMapper {
                default Object find(int id) { return null; }
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.ClassMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNSUPPORTED_MAPPER_TYPE,
        )
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.DefaultMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNSUPPORTED_METHOD_FORM,
        )
    }

    fun testMyBatisRowBoundsAndResultHandlerParametersFailClosed() {
        myFixture.addFileToProject(
            "fixture/SpecialMapper.java",
            """
            package fixture;

            import org.apache.ibatis.session.ResultHandler;
            import org.apache.ibatis.session.RowBounds;

            interface SpecialMapper {
                Object withBounds(int id, RowBounds bounds);
                void withHandler(int id, ResultHandler<Object> handler);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.SpecialMapper", "withBounds"),
            ),
            XmlMapperMethodCaptureFailure.UNSUPPORTED_SPECIAL_PARAMETER,
        )
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.SpecialMapper", "withHandler"),
            ),
            XmlMapperMethodCaptureFailure.UNSUPPORTED_SPECIAL_PARAMETER,
        )
    }

    fun testSourceCaptureFailuresAndPsiMismatchFailClosed() {
        myFixture.addFileToProject(
            "fixture/SourceFailureMapper.java",
            """
            package fixture;

            interface SourceFailureMapper {
                Object find(int id);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val id = statementId("fixture.SourceFailureMapper", "find")

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project = project,
                statementId = id,
                maxSourceLength = 8,
            ),
            XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE,
        )

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project = project,
                statementId = id,
                maxSourceLength = 1024,
                sourceCapture = { _, _ -> DependentMapperSourceCaptureResult.InvalidSource },
            ),
            XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE,
        )

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project = project,
                statementId = id,
                maxSourceLength = 1024,
                sourceCapture = { _, _ -> DependentMapperSourceCaptureResult.SourceChangedDuringCapture },
            ),
            XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE,
        )

        var captureCount = 0
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project = project,
                statementId = id,
                maxSourceLength = 1024,
                sourceCapture = { virtualFile, maxLength ->
                    when (
                        val result = DependentMapperSourceSnapshotAdapter.capture(
                            virtualFile,
                            maxLength,
                        )
                    ) {
                        is DependentMapperSourceCaptureResult.Captured -> {
                            captureCount++
                            if (captureCount == 2) {
                                DependentMapperSourceCaptureResult.Captured(
                                    result.snapshot.copy(
                                        revision = SourceRevision(result.snapshot.revision.value + ":drift"),
                                    ),
                                )
                            } else {
                                result
                            }
                        }
                        else -> result
                    }
                },
            ),
            XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE,
        )
        assertEquals(2, captureCount)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project = project,
                statementId = id,
                maxSourceLength = 1024,
                sourceCapture = { virtualFile, maxLength ->
                    when (
                        val result = DependentMapperSourceSnapshotAdapter.capture(
                            virtualFile,
                            maxLength,
                        )
                    ) {
                        is DependentMapperSourceCaptureResult.Captured ->
                            DependentMapperSourceCaptureResult.Captured(
                                result.snapshot.copy(
                                    content = result.snapshot.content + "\n// deterministic mismatch",
                                ),
                            )
                        else -> result
                    }
                },
            ),
            XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH,
        )
    }

    fun testDuplicateQualifiedMapperTypesFailAmbiguous() {
        myFixture.addFileToProject(
            "fixture/DuplicateMapperA.java",
            """
            package fixture;

            interface DuplicateMapper {
                Object find(int id);
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "fixture/DuplicateMapperB.java",
            """
            package fixture;

            interface DuplicateMapper {
                Object find(String id);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.DuplicateMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.AMBIGUOUS_MAPPER_TYPE,
        )
    }

    fun testStaticPrivateAndDefaultMethodsFailUnsupported() {
        myFixture.addFileToProject(
            "fixture/UnsupportedMethodMapper.java",
            """
            package fixture;

            interface UnsupportedMethodMapper {
                static Object staticFind(int id) { return null; }
                private Object privateFind(int id) { return null; }
                default Object defaultFind(int id) { return null; }
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        listOf("staticFind", "privateFind", "defaultFind").forEach { methodName ->
            assertFailure(
                XmlMapperMethodCaptureAdapter.capture(
                    project,
                    statementId("fixture.UnsupportedMethodMapper", methodName),
                ),
                XmlMapperMethodCaptureFailure.UNSUPPORTED_METHOD_FORM,
            )
        }
    }

    fun testBlankParamAliasFailsClosed() {
        myFixture.addFileToProject(
            "fixture/BlankAliasMapper.java",
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;

            interface BlankAliasMapper {
                Object find(@Param("") int id);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.BlankAliasMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNRESOLVED_PARAM_ALIAS,
        )
    }

    fun testCustomMapParameterCannotBeCapturedAsAnApplicationDto() {
        myFixture.addFileToProject(
            "fixture/MapMapper.java",
            """
            package fixture;
            class Filters extends java.util.HashMap<String, Object> {}
            interface MapMapper {
                Object find(Filters filters);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(project, statementId("fixture.MapMapper", "find")),
            XmlMapperMethodCaptureFailure.UNRESOLVED_PARAMETER_TYPE,
        )
    }

    fun testNonLiteralParamAliasAndUnresolvedParameterTypeFailClosed() {
        myFixture.addFileToProject(
            "fixture/AliasMapper.java",
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;

            interface AliasMapper {
                String ALIAS = "id";
                Object find(@Param(ALIAS) int id);
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "fixture/UnknownTypeMapper.java",
            """
            package fixture;

            interface UnknownTypeMapper {
                Object find(MissingType value);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.AliasMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNRESOLVED_PARAM_ALIAS,
        )
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.UnknownTypeMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNRESOLVED_PARAMETER_TYPE,
        )
    }

    fun testMissingMapperAndMissingMethodRemainTyped() {
        myFixture.addFileToProject(
            "fixture/ExistingMapper.java",
            """
            package fixture;

            interface ExistingMapper {
                Object actual();
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.MissingMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.UNRESOLVED_MAPPER_TYPE,
        )
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(
                project,
                statementId("fixture.ExistingMapper", "find"),
            ),
            XmlMapperMethodCaptureFailure.MISSING_METHOD,
        )
    }

    fun testDtoFieldsAndGettersRespectMyBatisPropertyNames() {
        val type = myFixture.addClass(
            """
            package fixture;
            public class FilteredProperties {
                public int id;
                public long serialVersionUID;
                public int ${'$'}internal;
                public long getSerialVersionUID() { return 1L; }
                public int get${'$'}hidden() { return 1; }
            }
            """.trimIndent(),
        )
        val properties = declaredDtoProperties(type)
        assertEquals(setOf("id"), properties.types.keys)
        assertEquals(setOf("id"), properties.defaultFields)
    }

    fun testStaticGetterBlocksBothFieldAndPrimitiveDefault() {
        val type = myFixture.addClass("package fixture; public class StaticGetter { public int id; public static int getId() { return 7; } }")
        val properties = declaredDtoProperties(type)
        assertFalse("id" in properties.types)
        assertFalse("id" in properties.defaultFields)
    }

    fun testPrimitiveBooleanGetterPairIsUnambiguous() {
        val type = myFixture.addClass(
            """
            package fixture;
            public class BooleanPair {
                public boolean enabled;
                public boolean getEnabled() { return false; }
                public boolean isEnabled() { return true; }
                public Boolean isBoxed() { return true; }
                public Boolean getBoxed() { return false; }
            }
            """.trimIndent(),
        )
        val properties = declaredDtoProperties(type)
        assertEquals("boolean", properties.types["enabled"]?.value)
        assertFalse("enabled" in properties.defaultFields)
        assertFalse("boxed" in properties.types)
    }

    fun testPrimitiveDefaultsRequirePlainFieldsWithoutApplicationInitialization() {
        fun defaults(name: String, body: String) = declaredDtoProperties(
            myFixture.addClass("package fixture; public class $name { public int id; $body }"),
        ).defaultFields

        assertEquals(setOf("id"), defaults("Plain", "static int count = 1;"))
        assertTrue(defaults("Constructed", "public Constructed() { id = 7; }").isEmpty())
        assertTrue(defaults("Initialized", "{ id = 7; }").isEmpty())
        assertTrue(defaults("Sibling", "int other = (id = 7);").isEmpty())
        assertTrue(defaults("Computed", "public int getId() { return 7; }").isEmpty())
    }

    fun testReferenceDefaultsExcludeComputedGettersAndInitializedFields() {
        fun defaults(name: String, body: String) = declaredDtoProperties(
            myFixture.addClass("package fixture; public class $name { $body }"),
        ).defaultFields

        assertEquals(setOf("label"), defaults("PlainRef", "public String label;"))
        assertTrue(defaults("ComputedRef", """public String getLabel() { return "ACTIVE"; }""").isEmpty())
        assertTrue(defaults("InitializedRef", """public String label = "ACTIVE";""").isEmpty())
        myFixture.addClass("""package fixture; public class BaseRef { public String base = "INIT"; }""")
        val sub = myFixture.addClass("package fixture; public class SubRef extends BaseRef { public String label; }")
        assertTrue(declaredDtoProperties(sub).defaultFields.isEmpty())
    }

    fun testDtoEligibilityUsesTheEditedDeclaration() {
        myFixture.addFileToProject(
            "fixture/Tagged.java",
            """package fixture; public interface Tagged { default String getTag() { return "x"; } }""",
        )
        val dto = myFixture.addFileToProject(
            "fixture/Filter.java",
            "package fixture; public class Filter implements Tagged { public int id; }",
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(Filter filter); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val initial = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        assertNull(initial.parameters.single().dtoProperties)
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(dto.virtualFile))
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText("package fixture; public class Filter { public int id; }")
        }
        assertFalse(PsiDocumentManager.getInstance(project).isCommitted(document))
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        assertEquals("int", capture.parameters.single().dtoProperties?.types?.get("id")?.value)
        assertEquals(document.text, capture.additionalSourceSnapshots.single().content)
    }

    fun testMarkerInterfacesKeepDirectSourceDtoEligible() {
        myFixture.addFileToProject(
            "fixture/MarkerFilter.java",
            """
            package fixture;
            public class MarkerFilter implements java.io.Serializable, java.lang.Cloneable {
                private static final long serialVersionUID = 1L;
                public int id;
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(MarkerFilter filter); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        val props = checkNotNull(capture.parameters.single().dtoProperties)
        val fieldId = "id"
        val intType = "int"
        assertEquals(intType, props.types[fieldId]?.value)
        assertTrue(fieldId in props.defaultFields)
        assertFalse("serialVersionUID" in props.types)
    }

    fun testExplicitObjectSuperclassKeepsDirectSourceDtoEligible() {
        myFixture.addFileToProject(
            "fixture/ExplicitObjectFilter.java",
            """
            package fixture;
            public class ExplicitObjectFilter extends Object {
                public int id;
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(ExplicitObjectFilter filter); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        val props = checkNotNull(capture.parameters.single().dtoProperties)
        val fieldId = "id"
        val intType = "int"
        assertEquals(intType, props.types[fieldId]?.value)
        assertTrue(fieldId in props.defaultFields)
    }

    private fun dtoSource(capture: XmlMapperMethodCapture, xml: String): XmlMapperPreparationSource {
        val statement = capture.statementId
        val graph = StatementSourceGraph(
            CapturedStatement(statement, StatementKind.SELECT, SourceRange(0, xml.length)),
            listOf(SourceSnapshot(statement.sourceFileId, SourceRevision("xml-r1"), xml)),
            emptyList(),
        )
        return XmlMapperPreparationSource(graph, mapperMethod = capture)
    }

    private fun prepareDto(capture: XmlMapperMethodCapture, xml: String, json: String): PreparationResult {
        val source = dtoSource(capture, xml)
        val contract = MyBatisInvocationContractFactory.build(source)
        val requirement = contract.requirements.single()
        val input = InputCodec.decode(json, requirement) as InputDecodeResult.Success
        val provided = ProvidedInput(requirement.id, input.value, ExecutionInputOrigin.USER_ENTERED)
        val env = InputEnvironment.validate(contract, listOf(provided)) as InputEnvironmentResult.Success
        val request = MyBatisPreparationRequest.create(source, contract, env.environment) as PreparationRequestResult.Ready
        return XmlMapperPreparationEngine.prepare(request.request)
    }

    fun testDependentDtoMustFitTheSameSourceLimitAsTheMapper() {
        val dto = "package fixture; public class Query { public int id; /*${"x".repeat(256)}*/ }"
        myFixture.addFileToProject("fixture/Query.java", dto)
        val mapper = "package fixture; interface OrderMapper { Object find(Query query); }"
        myFixture.addFileToProject(ORDER_MAPPER_PATH, mapper)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val statement = statementId(ORDER_MAPPER_CLASS, "find")
        assertFailure(
            XmlMapperMethodCaptureAdapter.capture(project, statement, maxSourceLength = mapper.length),
            XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE,
        )
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statement, maxSourceLength = dto.length))
        assertNotNull(capture.parameters.single().dtoProperties)
    }

    fun testNestedDtoRequiresTheCapturedBinaryNameInXml() {
        myFixture.addFileToProject(
            "fixture/Outer.java",
            "package fixture; public class Outer { public static class Query { public int id; } }",
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(Outer.Query query); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        val canonical = "fixture.Outer.Query"
        assertEquals(canonical, capture.parameters.single().typeIdentity.value)
        fun xml(type: String) = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="$ORDER_MAPPER_CLASS">
                <select id="find" parameterType="$type">SELECT #{id}</select>
            </mapper>
        """.trimIndent()
        fun prepare(type: String) = prepareDto(capture, xml(type), """{"id":7}""")
        val invalid = dtoSource(capture, xml("fixture\$Outer\$Query"))
        assertTrue(MyBatisInvocationContractFactory.build(invalid).isPreparationBlocked)
        val result = prepare("fixture.Outer\$Query") as PreparationResult.Success
        assertEquals(InputValue.IntegerValue(7.toBigInteger()), result.execution.orderedBindings.single().value)
        for (wrong in listOf(canonical, "fixture.Other\$Query", "other.Outer\$Query")) {
            val failure = prepare(wrong) as PreparationResult.Failed
            assertEquals("xml-preparation-dto-property-type-unproven", failure.failure.code)
        }
    }

    fun testDtoPropertyTypeSurvivesJsonAndBindAliasWithSourceFreshness() {
        val dto = myFixture.addFileToProject(
            "fixture/Query.java",
            """
            package fixture;
            public class Query {
                private java.time.LocalDate day;
                public java.time.LocalDate getDay() { return day; }
                public int id;
                public boolean enabled;
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(Query query); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val statement = statementId(ORDER_MAPPER_CLASS, "find")
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statement))
        val xml = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="$ORDER_MAPPER_CLASS">
                <select id="find" parameterType="fixture.Query">
                    <bind name="alias" value="day"/>
                    SELECT #{day}, #{alias}, #{id}
                    <if test="!enabled and _parameter.id == 0">WHERE active = 0</if>
                </select>
            </mapper>
        """.trimIndent()
        fun prepare(json: String): PreparationResult = prepareDto(capture, xml, json)
        val result = prepare("""{"day":"2026-01-01","id":7}""") as PreparationResult.Success
        val day = InputValue.DateValue(java.time.LocalDate.of(2026, 1, 1))
        assertEquals(
            listOf(day, day, InputValue.IntegerValue(java.math.BigInteger.valueOf(7))),
            result.execution.orderedBindings.map { it.value },
        )
        assertFalse(result.execution.sqlWithPlaceholders.contains("WHERE active = 0"))
        val omitted = prepare("""{"day":"2026-01-01"}""") as PreparationResult.Success
        assertTrue(omitted.execution.sqlWithPlaceholders.contains("WHERE active = 0"))
        assertEquals(InputValue.IntegerValue(java.math.BigInteger.ZERO), omitted.execution.orderedBindings.last().value)
        assertTrue(prepare("""{"day":"2026-01-01","id":null}""") is PreparationResult.Failed)
        assertTrue(prepare("""{"day":"invalid","id":7}""") is PreparationResult.Failed)
        assertTrue(prepare("""{"id":7}""") is PreparationResult.Failed)
        assertTrue(prepare("""{"day":"2026-01-01","id":7,"other":"unknown"}""") is PreparationResult.Failed)
        assertTrue(prepare("""{"day":"2026-01-01","id":2147483648}""") is PreparationResult.Failed)
        assertEquals("vfs:${dto.virtualFile.url}", capture.additionalSourceSnapshots.single().fileId.value)
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(dto.virtualFile))
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText(document.text.replace("java.time.LocalDate", "String"))
        }
        assertTrue(
            StatementSourceGraphRevalidator.revalidateSnapshots(capture.additionalSourceSnapshots)
                is SourceGraphRevalidationResult.Failed,
        )
    }

    fun testEnumPropertiesCannotSilentlyChangeConditionalSql() {
        myFixture.addFileToProject(
            "fixture/State.java",
            """
            package fixture;
            public enum State {
                OPEN { private final int ordinal = 92; }, CLOSED;
                public final String name = "Open";
                private final boolean active = false;
                public boolean isArchived() { return false; }
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(State state); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val statement = statementId(ORDER_MAPPER_CLASS, "find")
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statement))
        fun prepare(expression: String): PreparationResult {
            val xml = """
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="$ORDER_MAPPER_CLASS">
                    <select id="find">SELECT 1 <if test="$expression">WHERE active = 1</if></select>
                </mapper>
            """.trimIndent()
            val graph = StatementSourceGraph(
                CapturedStatement(statement, StatementKind.SELECT, SourceRange(0, xml.length)),
                listOf(SourceSnapshot(statement.sourceFileId, SourceRevision("enum-r1"), xml)),
                emptyList(),
            )
            val source = XmlMapperPreparationSource(graph, mapperMethod = capture)
            val contract = MyBatisInvocationContractFactory.build(source)
            val input = ProvidedInput(contract.requirements.single().id, InputValue.Text("OPEN"), ExecutionInputOrigin.USER_ENTERED)
            val env = InputEnvironment.validate(contract, listOf(input)) as InputEnvironmentResult.Success
            val request = MyBatisPreparationRequest.create(source, contract, env.environment) as PreparationRequestResult.Ready
            return XmlMapperPreparationEngine.prepare(request.request)
        }
        val fallback = prepare("unknownAlias == _parameter") as PreparationResult.Success
        assertTrue(fallback.execution.sqlWithPlaceholders.contains("WHERE active = 1"))
        for (expression in listOf(
            "name == 'Open'", "ordinal == 92", "_parameter.name == 'Open'", "_parameter.ordinal == 92",
            "active", "archived", "CLOSED == _parameter",
        )) {
            val result = prepare(expression)
            assertTrue("Unexpected acceptance of $expression", result is PreparationResult.Failed)
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, (result as PreparationResult.Failed).failure.kind)
        }
    }

    fun testEnumHierarchyIsRediscoveredAfterUncommittedParentEdits() {
        val parent = myFixture.addFileToProject(
            "fixture/Parent.java",
            """package fixture; public interface Parent { default String getName() { return "active"; } }""",
        )
        val middle = myFixture.addFileToProject("fixture/Middle.java", "package fixture; public interface Middle {}")
        val labels = myFixture.addFileToProject("fixture/Labels.java", "package fixture; public interface Labels {}")
        myFixture.addFileToProject("fixture/State.java", "package fixture; public enum State implements Labels { OPEN }")
        myFixture.addFileToProject(ORDER_MAPPER_PATH, "package fixture; interface OrderMapper { Object find(State state); }")
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        val files = FileDocumentManager.getInstance()
        val middleDoc = checkNotNull(files.getDocument(middle.virtualFile))
        val labelsDoc = checkNotNull(files.getDocument(labels.virtualFile))
        WriteCommandAction.runWriteCommandAction(project) {
            labelsDoc.setText("package fixture; public interface Labels extends Middle {}")
            middleDoc.setText("package fixture; public interface Middle extends Parent {}")
        }
        val psi = PsiDocumentManager.getInstance(project)
        assertFalse(psi.isCommitted(labelsDoc))
        assertFalse(psi.isCommitted(middleDoc))
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, statementId(ORDER_MAPPER_CLASS, "find")))
        for (file in listOf(labels, middle, parent)) {
            assertTrue(capture.additionalSourceSnapshots.any { it.fileId.value == "vfs:${file.virtualFile.url}" })
        }
        assertEquals(true, capture.parameters.single().enumMetadata?.propertyNames?.contains(PROP_NAME))
    }

    fun testEnumParameterCapturesConstantMetadataAndPreparesWithoutClassloadingUserEnum() {
        val labelInterfaceFile = myFixture.addFileToProject(
            "fixture/StatusLabels.java",
            """
            package fixture;

            public interface StatusLabels {
            }
            """.trimIndent(),
        )
        val enumFile = myFixture.addFileToProject(
            "fixture/OrderStatus.java",
            """
            package fixture;

            public enum OrderStatus implements StatusLabels {
                OPEN,
                CLOSED
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            ORDER_MAPPER_PATH,
            """
            package fixture;

            import org.apache.ibatis.annotations.Param;

            interface OrderMapper {
                Object findByStatus(@Param("status") OrderStatus status);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val stmtId = statementId(ORDER_MAPPER_CLASS, "findByStatus")
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, stmtId))
        val param = capture.parameters.single()
        assertEquals("fixture.OrderStatus", param.typeIdentity.value)
        assertEquals(JavaEnumMetadata(listOf("OPEN", "CLOSED"), overridesToString = false), param.enumMetadata)
        assertEquals(2, capture.additionalSourceSnapshots.size)
        assertTrue(capture.additionalSourceSnapshots.any { it.fileId.value == "vfs:${enumFile.virtualFile.url}" })
        assertTrue(capture.additionalSourceSnapshots.any { it.fileId.value == "vfs:${labelInterfaceFile.virtualFile.url}" })

        val xmlContent = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="$ORDER_MAPPER_CLASS">
                <select id="findByStatus">SELECT * FROM orders WHERE status = #{status}</select>
            </mapper>
        """.trimIndent()
        val xmlSnapshot = SourceSnapshot(stmtId.sourceFileId, SourceRevision("xml-r1"), xmlContent)
        val graph = StatementSourceGraph(
            CapturedStatement(stmtId, StatementKind.SELECT, SourceRange(0, xmlContent.length)),
            listOf(xmlSnapshot),
            emptyList(),
        )
        val source = XmlMapperPreparationSource(graph, mapperMethod = capture)
        assertTrue(
            "Enum source snapshot must be carried into XML additionalAuthoritySnapshots",
            source.additionalAuthoritySnapshots.any { it.fileId.value == "vfs:${enumFile.virtualFile.url}" },
        )
        val contract = MyBatisInvocationContractFactory.build(source)
        val requirement = contract.requirements.single()
        assertEquals(InputShape.SCALAR, requirement.expectedType.shape)
        assertEquals(InputScalarType.ENUM, requirement.expectedType.scalarType)
        assertEquals(listOf("OPEN", "CLOSED"), requirement.expectedType.enumConstants)

        val invalidDecode = InputCodec.decode("UNKNOWN", requirement)
        assertTrue(invalidDecode is InputDecodeResult.Failure)
        assertEquals(InputCodecFailureKind.INVALID_ENUM, (invalidDecode as InputDecodeResult.Failure).failure.kind)

        val validDecode = InputCodec.decode("OPEN", requirement) as InputDecodeResult.Success
        assertEquals(InputValue.Text("OPEN"), validDecode.value)

        val env = (
            InputEnvironment.validate(
                contract,
                listOf(ProvidedInput(requirement.id, validDecode.value, ExecutionInputOrigin.USER_ENTERED)),
            ) as InputEnvironmentResult.Success
            ).environment
        val request = (MyBatisPreparationRequest.create(source, contract, env) as PreparationRequestResult.Ready).request
        val prepared = XmlMapperPreparationEngine.prepare(request)
        assertTrue("Expected enum preparation success, got $prepared", prepared is PreparationResult.Success)
        val execution = (prepared as PreparationResult.Success).execution
        assertEquals("SELECT * FROM orders WHERE status = ?", execution.sqlWithPlaceholders.trim())
        assertEquals(InputValue.Text("OPEN"), execution.orderedBindings.single().value)

        // Freshness check: editing OrderStatus.java invalidates the captured enum source snapshot
        assertEquals(
            SourceGraphRevalidationResult.Current,
            StatementSourceGraphRevalidator.revalidateSnapshots(capture.additionalSourceSnapshots),
        )
        val enumDoc = FileDocumentManager.getInstance().getDocument(enumFile.virtualFile)!!
        WriteCommandAction.runWriteCommandAction(project) {
            enumDoc.setText("package fixture;\npublic enum OrderStatus { CLOSED }\n")
        }
        assertTrue(
            StatementSourceGraphRevalidator.revalidateSnapshots(capture.additionalSourceSnapshots)
                is SourceGraphRevalidationResult.Failed,
        )
    }

    fun testCompiledJarAndJdkEnumParametersCaptureWithoutBinarySnapshotFailure() {
        myFixture.addFileToProject(
            "fixture/CompiledEnumMapper.java",
            """
            package fixture;

            import java.time.DayOfWeek;
            import org.apache.ibatis.annotations.Param;
            import org.apache.ibatis.mapping.SqlCommandType;

            interface CompiledEnumMapper {
                Object find(@Param("dow") DayOfWeek dow, @Param("cmd") SqlCommandType cmd);
            }
            """.trimIndent(),
        )
        IndexingTestUtil.waitUntilIndexesAreReady(project)

        val stmtId = statementId("fixture.CompiledEnumMapper", "find")
        val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, stmtId))
        assertEquals(2, capture.parameters.size)
        assertEquals("java.time.DayOfWeek", capture.parameters[0].typeIdentity.value)
        assertTrue(capture.parameters[0].enumMetadata?.constantNames?.contains(DAY_MONDAY) == true)
        assertEquals("org.apache.ibatis.mapping.SqlCommandType", capture.parameters[1].typeIdentity.value)
        assertTrue(capture.parameters[1].enumMetadata?.constantNames?.contains("SELECT") == true)
        assertTrue(
            "Compiled library/JDK enums must not enter additionalSourceSnapshots",
            capture.additionalSourceSnapshots.isEmpty(),
        )
    }

    fun testCompiledEnumWithConstantBodiesIsTreatedAsOverridingToString() {
        val libDir = Files.createTempDirectory("zmybatis-compiled-enum")
        val srcFile = libDir.resolve("CompiledBodyEnum.java")
        val outDir = Files.createDirectories(libDir.resolve("out"))
        val jarFile = libDir.resolve("compiled-body-enum.jar").toFile()
        try {
            Files.writeString(
                srcFile,
                """package fixture; public enum CompiledBodyEnum { A { @Override public String toString() { return "x"; } public String getName() { return "custom"; } } }""",
            )
            val compiler = checkNotNull(javax.tools.ToolProvider.getSystemJavaCompiler())
            assertEquals(0, compiler.run(null, null, null, "-d", outDir.toString(), srcFile.toString()))
            java.util.jar.JarOutputStream(jarFile.outputStream()).use { jar ->
                Files.walk(outDir).use { paths ->
                    paths.filter { Files.isRegularFile(it) }.forEach { cls ->
                        jar.putNextEntry(java.util.jar.JarEntry("fixture/${cls.fileName}"))
                        jar.write(Files.readAllBytes(cls))
                        jar.closeEntry()
                    }
                }
            }
            VfsRootAccess.allowRootAccess(testRootDisposable, jarFile.absolutePath)
            PsiTestUtil.addLibrary(module, "compiled-body-enum", jarFile.parent, jarFile.name)

            myFixture.addFileToProject(
                "fixture/CompiledBodyEnumMapper.java",
                """
                package fixture;

                import java.time.DayOfWeek;
                import org.apache.ibatis.annotations.Param;

                interface CompiledBodyEnumMapper {
                    Object find(@Param("dow") DayOfWeek dow, @Param("body") CompiledBodyEnum body);
                }
                """.trimIndent(),
            )
            IndexingTestUtil.waitUntilIndexesAreReady(project)

            val stmtId = statementId("fixture.CompiledBodyEnumMapper", "find")
            val capture = captured(XmlMapperMethodCaptureAdapter.capture(project, stmtId))
            val dowMeta = checkNotNull(capture.parameters[0].enumMetadata)
            val bodyMeta = checkNotNull(capture.parameters[1].enumMetadata)
            assertEquals(false, dowMeta.overridesToString)
            assertEquals(true, bodyMeta.overridesToString)
            assertFalse(PROP_NAME in dowMeta.propertyNames)
            assertTrue(PROP_NAME in bodyMeta.propertyNames)
            assertTrue("ordinal" in bodyMeta.propertyNames)
            assertTrue(capture.additionalSourceSnapshots.isEmpty())

            val xml = """
                <?xml version="1.0" encoding="UTF-8" ?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="fixture.CompiledBodyEnumMapper">
                  <select id="find">SELECT 1 <if test="dow.name == 'MONDAY'">WHERE active = 1</if></select>
                </mapper>
            """.trimIndent()
            val controlSource = dtoSource(capture, xml)
            val controlContract = MyBatisInvocationContractFactory.build(controlSource)
            val controlInputs = listOf(
                ProvidedInput(controlContract.requirements[0].id, InputValue.Text(DAY_MONDAY), ExecutionInputOrigin.USER_ENTERED),
                ProvidedInput(controlContract.requirements[1].id, InputValue.Text("A"), ExecutionInputOrigin.USER_ENTERED),
            )
            val controlEnv = InputEnvironment.validate(controlContract, controlInputs) as InputEnvironmentResult.Success
            val controlReq = MyBatisPreparationRequest.create(controlSource, controlContract, controlEnv.environment) as PreparationRequestResult.Ready
            val controlPrepared = XmlMapperPreparationEngine.prepare(controlReq.request) as PreparationResult.Success
            assertEquals("SELECT 1 WHERE active = 1", controlPrepared.execution.sqlWithPlaceholders.trim().replace(Regex("\\s+"), " "))

            val bodyXml = xml.replace("dow.name == 'MONDAY'", "body.name == 'custom'")
            val bodySource = dtoSource(capture, bodyXml)
            val bodyContract = MyBatisInvocationContractFactory.build(bodySource)
            val bodyInputs = listOf(
                ProvidedInput(bodyContract.requirements[0].id, InputValue.Text(DAY_MONDAY), ExecutionInputOrigin.USER_ENTERED),
                ProvidedInput(bodyContract.requirements[1].id, InputValue.Text("A"), ExecutionInputOrigin.USER_ENTERED),
            )
            val bodyEnv = InputEnvironment.validate(bodyContract, bodyInputs) as InputEnvironmentResult.Success
            val bodyReq = MyBatisPreparationRequest.create(bodySource, bodyContract, bodyEnv.environment) as PreparationRequestResult.Ready
            val bodyPrepared = XmlMapperPreparationEngine.prepare(bodyReq.request) as PreparationResult.Failed
            assertEquals(PreparationFailureKind.UNSUPPORTED_SEMANTIC, bodyPrepared.failure.kind)
        } finally {
            libDir.toFile().deleteRecursively()
        }
    }

    private fun statementId(namespace: String, methodName: String) = XmlStatementId(
        SourceFileId("vfs:/fixture/Mapper.xml"),
        namespace,
        methodName,
    )

    private fun captured(result: XmlMapperMethodCaptureResult) = when (result) {
        is XmlMapperMethodCaptureResult.Captured -> result.capture
        is XmlMapperMethodCaptureResult.Failed -> throw AssertionError(
            "Expected XML mapper method capture success but got " + result.failure,
        )
    }

    private fun assertFailure(
        result: XmlMapperMethodCaptureResult,
        expected: XmlMapperMethodCaptureFailure,
    ) {
        val failure = result as? XmlMapperMethodCaptureResult.Failed
            ?: throw AssertionError("Expected failure " + expected + " but capture succeeded")
        assertEquals(expected, failure.failure)
    }
}
