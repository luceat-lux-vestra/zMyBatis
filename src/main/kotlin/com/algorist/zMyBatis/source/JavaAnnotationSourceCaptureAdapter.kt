package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.CapturedStatement
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementVariantsCapture
import com.algorist.zMyBatis.core.source.JavaAnnotationStatementVariant
import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaStatementId
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.MethodSignature
import com.algorist.zMyBatis.core.source.SourceDependencyEdge
import com.algorist.zMyBatis.core.source.SourceFileId
import com.algorist.zMyBatis.core.source.SourceRange
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.StatementKind
import com.algorist.zMyBatis.core.source.StatementSourceGraph
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiCompiledElement
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.PsiTreeUtil

sealed interface JavaAnnotationSourceCaptureResult {
    data class Captured(val capture: JavaAnnotationStatementVariantsCapture) : JavaAnnotationSourceCaptureResult

    data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : JavaAnnotationSourceCaptureResult
}

enum class JavaAnnotationSourceCaptureFailure {
    MISSING_VIRTUAL_FILE,
    SOURCE_CHANGED_DURING_CAPTURE,
    INVALID_CARET_OFFSET,
    UNSUPPORTED_KOTLIN_SOURCE,
    UNSUPPORTED_SOURCE_LANGUAGE,
    MISSING_METHOD,
    UNSUPPORTED_METHOD_FORM,
    PROVIDER_ANNOTATION,
    MISSING_STATEMENT_ANNOTATION,
    AMBIGUOUS_STATEMENT_ANNOTATION,
    UNSUPPORTED_AFFECT_DATA,
    UNSUPPORTED_LANGUAGE_DRIVER,
    UNRESOLVED_MAPPER_TYPE,
    UNRESOLVED_PARAMETER_TYPE,
    UNRESOLVED_PARAM_ALIAS,
    UNRESOLVED_ANNOTATION_VALUE,
    DEPENDENT_SOURCE_UNAVAILABLE,
    CONSTANT_DEPENDENCY_CYCLE,
    SOURCE_PSI_MISMATCH,
}

object JavaAnnotationSourceCaptureAdapter {
    private const val DEFAULT_MAX_DEPENDENT_CONTENT_LENGTH = 2 * 1024 * 1024
    private const val PARAM_ANNOTATION = "org.apache.ibatis.annotations.Param"
    private const val LANG_ANNOTATION = "org.apache.ibatis.annotations.Lang"

    private val statementAnnotations = linkedMapOf(
        "org.apache.ibatis.annotations.Select" to StatementKind.SELECT,
        "org.apache.ibatis.annotations.Insert" to StatementKind.INSERT,
        "org.apache.ibatis.annotations.Update" to StatementKind.UPDATE,
        "org.apache.ibatis.annotations.Delete" to StatementKind.DELETE,
    )

    private val statementAnnotationContainers = statementAnnotations.entries.associateTo(linkedMapOf()) {
        "${it.key}.List" to it.value
    }

    private val providerAnnotations = setOf(
        "org.apache.ibatis.annotations.SelectProvider",
        "org.apache.ibatis.annotations.InsertProvider",
        "org.apache.ibatis.annotations.UpdateProvider",
        "org.apache.ibatis.annotations.DeleteProvider",
    )

    private val providerAnnotationContainers = providerAnnotations.mapTo(linkedSetOf()) { "$it.List" }

    fun capture(
        project: Project,
        editor: Editor,
        maxDependentContentLength: Int = DEFAULT_MAX_DEPENDENT_CONTENT_LENGTH,
    ): JavaAnnotationSourceCaptureResult {
        require(maxDependentContentLength in 1 until Int.MAX_VALUE) {
            "max dependent content length must be positive and leave room for the overflow probe"
        }

        val beforeSynchronization = when (val result = ActiveEditorSourceSnapshotAdapter.capture(editor)) {
            is ActiveEditorSourceCaptureResult.Captured -> result.capture
            ActiveEditorSourceCaptureResult.MissingVirtualFile -> return failed(
                JavaAnnotationSourceCaptureFailure.MISSING_VIRTUAL_FILE,
            )
            ActiveEditorSourceCaptureResult.SourceChangedDuringCapture -> return failed(
                JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE,
            )
            is ActiveEditorSourceCaptureResult.InvalidCaretOffset -> return failed(
                JavaAnnotationSourceCaptureFailure.INVALID_CARET_OFFSET,
            )
        }

        val documentManager = PsiDocumentManager.getInstance(project)
        documentManager.commitDocument(editor.document)

        val afterSynchronization = when (val result = ActiveEditorSourceSnapshotAdapter.capture(editor)) {
            is ActiveEditorSourceCaptureResult.Captured -> result.capture
            ActiveEditorSourceCaptureResult.MissingVirtualFile -> return failed(
                JavaAnnotationSourceCaptureFailure.MISSING_VIRTUAL_FILE,
            )
            ActiveEditorSourceCaptureResult.SourceChangedDuringCapture -> return failed(
                JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE,
            )
            is ActiveEditorSourceCaptureResult.InvalidCaretOffset -> return failed(
                JavaAnnotationSourceCaptureFailure.INVALID_CARET_OFFSET,
            )
        }

        if (beforeSynchronization != afterSynchronization) {
            return failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
        }

        val psiFile = documentManager.getPsiFile(editor.document)
            ?: return failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        if (psiFile !is PsiJavaFile) {
            return failed(
                if (psiFile.language.id.equals("kotlin", ignoreCase = true)) {
                    JavaAnnotationSourceCaptureFailure.UNSUPPORTED_KOTLIN_SOURCE
                } else {
                    JavaAnnotationSourceCaptureFailure.UNSUPPORTED_SOURCE_LANGUAGE
                },
            )
        }
        if (psiFile.text != afterSynchronization.snapshot.content) {
            return failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        }

        val element = elementAtCaret(psiFile, afterSynchronization.caretOffset)
            ?: return failed(JavaAnnotationSourceCaptureFailure.MISSING_METHOD)
        val method = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java, false)
            ?: return failed(JavaAnnotationSourceCaptureFailure.MISSING_METHOD)
        if (method.containingFile !== psiFile || !rangeMatchesSnapshot(method, afterSynchronization.snapshot)) {
            return failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        }
        if (method.hasModifierProperty(PsiModifier.DEFAULT)) {
            return failed(JavaAnnotationSourceCaptureFailure.UNSUPPORTED_METHOD_FORM)
        }

        val methodAnnotations = method.modifierList.annotations.toList()
        if (
            methodAnnotations.any { annotation ->
                providerAnnotations.any { annotationMatches(annotation, it) } ||
                    providerAnnotationContainers.any { annotationMatches(annotation, it) }
            }
        ) {
            return failed(JavaAnnotationSourceCaptureFailure.PROVIDER_ANNOTATION)
        }
        if (method.hasAnnotation(LANG_ANNOTATION)) {
            return failed(JavaAnnotationSourceCaptureFailure.UNSUPPORTED_LANGUAGE_DRIVER)
        }
        val statementAnnotationVariants = when (
            val resolution = resolveStatementAnnotations(methodAnnotations)
        ) {
            is StatementAnnotationsResolution.Ready -> resolution.annotations
            StatementAnnotationsResolution.Failed ->
                return failed(JavaAnnotationSourceCaptureFailure.AMBIGUOUS_STATEMENT_ANNOTATION)
        }
        if (statementAnnotationVariants.isEmpty()) {
            return failed(JavaAnnotationSourceCaptureFailure.MISSING_STATEMENT_ANNOTATION)
        }
        if (
            statementAnnotationVariants.any { (annotation, statementKind) ->
                statementKind == StatementKind.SELECT &&
                    annotation.findDeclaredAttributeValue("affectData") != null
            }
        ) {
            return failed(JavaAnnotationSourceCaptureFailure.UNSUPPORTED_AFFECT_DATA)
        }

        val qualifiedMapperType = method.containingClass?.qualifiedName
            ?.takeIf(String::isNotBlank)
            ?: return failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_MAPPER_TYPE)

        val parameterTypeIdentities = mutableListOf<JavaTypeIdentity>()
        method.parameterList.parameters.forEach { parameter ->
            val identity = parameterTypeIdentity(parameter.type)
                ?: return failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            parameterTypeIdentities += identity
        }

        val state = CaptureState(
            project = project,
            activeSnapshot = afterSynchronization.snapshot,
            maxDependentContentLength = maxDependentContentLength,
        )

        val parameters = mutableListOf<JavaMethodParameterMetadata>()
        method.parameterList.parameters.forEachIndexed { index, parameter ->
            val paramAnnotation = parameter.getAnnotation(PARAM_ANNOTATION)
            val paramAlias = if (paramAnnotation == null) {
                null
            } else {
                when (
                    val resolution = resolveAnnotationSingleString(
                        paramAnnotation,
                        afterSynchronization.snapshot.fileId,
                        state,
                    )
                ) {
                    is StringResolution.Resolved -> resolution.value.takeIf(String::isNotBlank)
                        ?: return failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAM_ALIAS)
                    is StringResolution.Failed -> return failed(
                        if (resolution.failure == JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE) {
                            JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAM_ALIAS
                        } else {
                            resolution.failure
                        },
                    )
                }
            }
            val enumMeta = when (val enumRes = captureEnumMetadata(parameter.type, state)) {
                is EnumResolution.None -> null
                is EnumResolution.Resolved -> enumRes.metadata
                is EnumResolution.Failed -> return failed(enumRes.failure)
            }
            parameters += JavaMethodParameterMetadata(
                index = index,
                sourceName = parameter.name.takeIf { it.isNotBlank() },
                typeIdentity = parameterTypeIdentities[index],
                myBatisParamAlias = paramAlias,
                enumMetadata = enumMeta,
            )
        }

        val resolvedVariants = mutableListOf<ResolvedStatementVariant>()
        statementAnnotationVariants.forEach { (annotation, statementKind) ->
            val databaseId = annotation.findDeclaredAttributeValue("databaseId")?.let { member ->
                when (
                    val resolution = resolveStringMember(
                        member,
                        afterSynchronization.snapshot.fileId,
                        state,
                    )
                ) {
                    // MyBatis annotations use the empty string as the default key, but all
                    // non-empty values (including whitespace) are matched exactly.
                    is StringResolution.Resolved -> resolution.value.takeIf(String::isNotEmpty)
                    is StringResolution.Failed -> return failed(resolution.failure)
                }
            }
            val sqlSegments = when (
                val resolution = resolveAnnotationStrings(
                    annotation,
                    afterSynchronization.snapshot.fileId,
                    state,
                )
            ) {
                is StringsResolution.Resolved -> resolution.values
                is StringsResolution.Failed -> return failed(resolution.failure)
            }
            resolvedVariants += ResolvedStatementVariant(databaseId, statementKind, sqlSegments)
        }
        if (resolvedVariants.groupBy { it.databaseId }.values.any { it.size != 1 }) {
            return failed(JavaAnnotationSourceCaptureFailure.AMBIGUOUS_STATEMENT_ANNOTATION)
        }

        val methodRange = method.textRange
        val statementId = JavaStatementId(
            sourceFileId = afterSynchronization.snapshot.fileId,
            qualifiedMapperType = qualifiedMapperType,
            methodSignature = MethodSignature(method.name, parameterTypeIdentities),
        )
        val statement = CapturedStatement(
            id = statementId,
            kind = resolvedVariants.first().statementKind,
            sourceRange = SourceRange(methodRange.startOffset, methodRange.endOffset),
        )

        val graph = try {
            StatementSourceGraph(
                rootStatement = statement,
                sourceSnapshots = state.snapshots(),
                dependencies = state.dependencies(),
            )
        } catch (_: IllegalArgumentException) {
            return failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        }

        return JavaAnnotationSourceCaptureResult.Captured(
            JavaAnnotationStatementVariantsCapture(
                sourceGraph = graph,
                variants = resolvedVariants.map {
                    JavaAnnotationStatementVariant(it.databaseId, it.statementKind, it.sqlSegments)
                },
                parameters = parameters,
                additionalAuthoritySnapshots = state.additionalAuthoritySnapshots(),
            ),
        )
    }

    private fun elementAtCaret(file: PsiJavaFile, caretOffset: Int): PsiElement? {
        if (file.textLength == 0) return null
        val effectiveOffset = if (caretOffset == file.textLength) caretOffset - 1 else caretOffset
        if (effectiveOffset !in 0 until file.textLength) return null
        return file.findElementAt(effectiveOffset)
    }

    private fun rangeMatchesSnapshot(element: PsiElement, snapshot: SourceSnapshot): Boolean {
        val range = element.textRange
        return range.startOffset >= 0 &&
            range.endOffset <= snapshot.content.length &&
            snapshot.content.substring(range.startOffset, range.endOffset) == element.text
    }

    private fun annotationMatches(annotation: PsiAnnotation, annotationName: String): Boolean =
        annotation.hasQualifiedName(annotationName)

    private fun resolveStatementAnnotations(
        annotations: List<PsiAnnotation>,
    ): StatementAnnotationsResolution {
        val resolved = mutableListOf<Pair<PsiAnnotation, StatementKind>>()
        annotations.forEach { annotation ->
            val direct = statementAnnotations.entries.firstOrNull { (annotationName, _) ->
                annotationMatches(annotation, annotationName)
            }
            if (direct != null) {
                resolved += annotation to direct.value
                return@forEach
            }

            val container = statementAnnotationContainers.entries.firstOrNull { (annotationName, _) ->
                annotationMatches(annotation, annotationName)
            } ?: return@forEach
            val directAnnotationName = container.key.removeSuffix(".List")
            val value = annotation.findAttributeValue("value")
                ?: return StatementAnnotationsResolution.Failed
            val members = if (value is PsiArrayInitializerMemberValue) {
                value.initializers.toList()
            } else {
                listOf(value)
            }
            if (members.isEmpty()) return StatementAnnotationsResolution.Failed
            members.forEach { member ->
                val nested = member as? PsiAnnotation
                    ?: return StatementAnnotationsResolution.Failed
                if (!annotationMatches(nested, directAnnotationName)) {
                    return StatementAnnotationsResolution.Failed
                }
                resolved += nested to container.value
            }
        }
        return StatementAnnotationsResolution.Ready(resolved)
    }


    private fun parameterTypeIdentity(type: PsiType): JavaTypeIdentity? {
        if (!isResolvableType(type)) return null
        val canonicalText = type.canonicalText.takeIf(String::isNotBlank) ?: return null
        return JavaTypeIdentity(canonicalText)
    }

    private fun captureEnumMetadata(
        type: PsiType,
        state: CaptureState,
    ): EnumResolution {
        val initialClass = (type as? PsiClassType)?.resolve() ?: return EnumResolution.None
        if (!initialClass.isEnum) return EnumResolution.None

        val enumClass = if (isEditableJavaSourceEnum(initialClass)) {
            when (val synced = state.authoritativeEnumClass(initialClass)) {
                is EnumClassResolution.Resolved -> synced.enumClass
                is EnumClassResolution.Failed -> return EnumResolution.Failed(synced.failure)
            }
        } else {
            initialClass
        }

        for (superType in collectEditableJavaSuperTypes(enumClass)) {
            when (val synced = state.authoritativeSuperType(superType)) {
                is EnumClassResolution.Resolved -> Unit
                is EnumClassResolution.Failed -> return EnumResolution.Failed(synced.failure)
            }
        }

        val constants = enumClass.fields
            .filterIsInstance<PsiEnumConstant>()
            .mapNotNull { it.name.takeIf(String::isNotBlank) }
            .distinct()
        return EnumResolution.Resolved(
            JavaEnumMetadata(
                constantNames = constants,
                overridesToString = enumOverridesToString(enumClass),
                definesNamePropertyGetter = enumDefinesPropertyGetter(enumClass, "getName", "isName"),
                definesOrdinalPropertyGetter = enumDefinesPropertyGetter(enumClass, "getOrdinal", "isOrdinal"),
            ),
        )
    }

    internal fun collectEditableJavaSuperTypes(psiClass: PsiClass): List<PsiClass> {
        val visited = LinkedHashSet<PsiClass>()
        val result = ArrayList<PsiClass>()
        fun visit(current: PsiClass) {
            for (superClass in current.supers) {
                val qualified = superClass.qualifiedName
                if (qualified == "java.lang.Enum" || qualified == "java.lang.Object") continue
                if (!visited.add(superClass)) continue
                if (isEditableJavaSourceEnum(superClass)) {
                    result += superClass
                }
                visit(superClass)
            }
        }
        visit(psiClass)
        return result
    }

    internal fun isEditableJavaSourceEnum(psiClass: PsiClass): Boolean {
        if (psiClass is PsiCompiledElement) return false
        val file = psiClass.containingFile as? PsiJavaFile ?: return false
        if (file is PsiCompiledElement) return false
        val vf = file.virtualFile ?: return false
        return !vf.fileType.isBinary
    }

    internal fun enumOverridesToString(psiClass: PsiClass): Boolean {
        val hasClassOverride = psiClass.findMethodsByName("toString", true).any { method ->
            method.parameterList.isEmpty &&
                !method.hasModifierProperty(PsiModifier.ABSTRACT) &&
                method.containingClass?.qualifiedName !in setOf("java.lang.Enum", "java.lang.Object")
        }
        if (hasClassOverride) return true
        return psiClass.fields.filterIsInstance<PsiEnumConstant>().any { constant ->
            constant.initializingClass?.findMethodsByName("toString", false)?.any {
                it.parameterList.isEmpty && !it.hasModifierProperty(PsiModifier.ABSTRACT)
            } == true
        }
    }

    internal fun enumDefinesPropertyGetter(psiClass: PsiClass, vararg methodNames: String): Boolean {
        val hasClassGetter = methodNames.any { name ->
            psiClass.findMethodsByName(name, true).any { method ->
                method.parameterList.isEmpty &&
                    method.containingClass?.qualifiedName !in setOf("java.lang.Enum", "java.lang.Object")
            }
        }
        if (hasClassGetter) return true
        return psiClass.fields.filterIsInstance<PsiEnumConstant>().any { constant ->
            val body = constant.initializingClass ?: return@any false
            methodNames.any { name ->
                body.findMethodsByName(name, false).any { it.parameterList.isEmpty }
            }
        }
    }

    private fun isResolvableType(type: PsiType): Boolean = when (type) {
        is PsiPrimitiveType -> true
        is PsiArrayType -> isResolvableType(type.componentType)
        is PsiWildcardType -> type.bound?.let(::isResolvableType) ?: true
        is PsiClassType -> type.resolve() != null && type.parameters.all(::isResolvableType)
        else -> false
    }

    private fun resolveAnnotationStrings(
        annotation: PsiAnnotation,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): StringsResolution {
        val value = annotation.findAttributeValue("value")
            ?: return StringsResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        val values = if (value is PsiArrayInitializerMemberValue) value.initializers.toList() else listOf(value)
        if (values.isEmpty()) {
            return StringsResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }

        val resolved = mutableListOf<String>()
        values.forEach { member ->
            when (val result = resolveStringMember(member, ownerFileId, state)) {
                is StringResolution.Resolved -> resolved += result.value
                is StringResolution.Failed -> return StringsResolution.Failed(result.failure)
            }
        }
        return StringsResolution.Resolved(resolved)
    }

    private fun resolveAnnotationSingleString(
        annotation: PsiAnnotation,
        ownerFileId: SourceFileId,
        state: CaptureState,
        attributeName: String = "value",
    ): StringResolution {
        val value = annotation.findAttributeValue(attributeName)
            ?: return StringResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        if (value is PsiArrayInitializerMemberValue) {
            return StringResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }
        return resolveStringMember(value, ownerFileId, state)
    }

    private fun resolveStringMember(
        member: PsiAnnotationMemberValue,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): StringResolution = if (member is PsiExpression) {
        resolveStringExpression(member, ownerFileId, state)
    } else {
        StringResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
    }

    private fun resolveStringExpression(
        expression: PsiExpression,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): StringResolution = when (val resolution = resolveConstantExpression(expression, ownerFileId, state)) {
        is ConstantResolution.Resolved -> if (resolution.value is String) {
            StringResolution.Resolved(resolution.value)
        } else {
            StringResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }
        is ConstantResolution.Failed -> StringResolution.Failed(resolution.failure)
    }

    private fun resolveConstantExpression(
        expression: PsiExpression,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): ConstantResolution = when (expression) {
        is PsiLiteralExpression -> expression.value?.let(ConstantResolution::Resolved)
            ?: ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        is PsiReferenceExpression -> resolveConstantReference(expression, ownerFileId, state)
        is PsiParenthesizedExpression -> expression.expression?.let {
            resolveConstantExpression(it, ownerFileId, state)
        } ?: ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        else -> {
            when (val dependencyResolution = prepareConstantDependencies(expression, ownerFileId, state)) {
                is ConstantResolution.Failed -> dependencyResolution
                is ConstantResolution.Resolved -> {
                    val value = JavaPsiFacade.getInstance(state.project)
                        .constantEvaluationHelper
                        .computeConstantExpression(expression)
                    if (isSupportedConstantValue(value)) {
                        ConstantResolution.Resolved(value!!)
                    } else {
                        ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
                    }
                }
            }
        }
    }

    private fun prepareConstantDependencies(
        expression: PsiExpression,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): ConstantResolution {
        val references = PsiTreeUtil.findChildrenOfType(expression, PsiReferenceExpression::class.java)
            .filter { it.parent !is PsiReferenceExpression }
            .sortedBy { it.textRange.startOffset }
        references.forEach { reference ->
            when (val resolution = resolveConstantReference(reference, ownerFileId, state)) {
                is ConstantResolution.Resolved -> Unit
                is ConstantResolution.Failed -> return resolution
            }
        }
        return ConstantResolution.Resolved(Unit)
    }

    private fun resolveConstantReference(
        reference: PsiReferenceExpression,
        ownerFileId: SourceFileId,
        state: CaptureState,
    ): ConstantResolution {
        val initiallyResolvedField = reference.resolve() as? PsiField
            ?: return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        val fieldResolution = state.authoritativeField(initiallyResolvedField)
        val field: PsiField
        val requiredSnapshot: SourceSnapshot
        when (fieldResolution) {
            is FieldResolution.Resolved -> {
                field = fieldResolution.field
                requiredSnapshot = fieldResolution.snapshot
            }
            is FieldResolution.Failed -> return ConstantResolution.Failed(fieldResolution.failure)
        }

        if (!field.hasModifierProperty(PsiModifier.STATIC) || !field.hasModifierProperty(PsiModifier.FINAL)) {
            return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }
        if (!isSupportedConstantFieldType(field.type)) {
            return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }

        val ownerSnapshot = state.snapshot(ownerFileId)
            ?: return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        val referenceRange = reference.textRange
        if (
            referenceRange.startOffset < 0 ||
            referenceRange.endOffset > ownerSnapshot.content.length ||
            ownerSnapshot.content.substring(referenceRange.startOffset, referenceRange.endOffset) != reference.text
        ) {
            return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
        }
        state.addDependency(
            SourceDependencyEdge(
                dependentFileId = ownerFileId,
                requiredFileId = requiredSnapshot.fileId,
                referenceRange = SourceRange(referenceRange.startOffset, referenceRange.endOffset),
            ),
        )

        val containingClassName = field.containingClass?.qualifiedName
            ?: return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        val fieldKey = "${requiredSnapshot.fileId.value}#$containingClassName#${field.name}"
        state.resolvedFieldValue(fieldKey)?.let { return ConstantResolution.Resolved(it) }
        if (!state.beginResolvingField(fieldKey)) {
            return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.CONSTANT_DEPENDENCY_CYCLE)
        }

        val initializer = field.initializer
        val dependencyProof = if (initializer == null) {
            ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        } else {
            resolveConstantExpression(initializer, requiredSnapshot.fileId, state)
        }
        state.endResolvingField(fieldKey)
        if (dependencyProof is ConstantResolution.Failed) {
            return dependencyProof
        }

        val compilerValue = field.computeConstantValue()
        if (!isSupportedConstantValue(compilerValue)) {
            return ConstantResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
        }
        state.rememberFieldValue(fieldKey, compilerValue!!)
        return ConstantResolution.Resolved(compilerValue)
    }

    private fun isSupportedConstantFieldType(type: PsiType): Boolean =
        type is PsiPrimitiveType || type.canonicalText == "java.lang.String" || type.canonicalText == "String"

    private fun isSupportedConstantValue(value: Any?): Boolean =
        value is String || value is Number || value is Boolean || value is Char

    private fun failed(failure: JavaAnnotationSourceCaptureFailure): JavaAnnotationSourceCaptureResult =
        JavaAnnotationSourceCaptureResult.Failed(failure)

    private data class ResolvedStatementVariant(
        val databaseId: String?,
        val statementKind: StatementKind,
        val sqlSegments: List<String>,
    )

    private sealed interface StatementAnnotationsResolution {
        data class Ready(
            val annotations: List<Pair<PsiAnnotation, StatementKind>>,
        ) : StatementAnnotationsResolution

        data object Failed : StatementAnnotationsResolution
    }

    private sealed interface StringResolution {
        data class Resolved(val value: String) : StringResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : StringResolution
    }

    private sealed interface StringsResolution {
        data class Resolved(val values: List<String>) : StringsResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : StringsResolution
    }

    private sealed interface ConstantResolution {
        data class Resolved(val value: Any) : ConstantResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : ConstantResolution
    }

    private sealed interface SnapshotResolution {
        data class Resolved(val snapshot: SourceSnapshot) : SnapshotResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : SnapshotResolution
    }

    private sealed interface FieldResolution {
        data class Resolved(val field: PsiField, val snapshot: SourceSnapshot) : FieldResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : FieldResolution
    }

    private sealed interface EnumResolution {
        data object None : EnumResolution
        data class Resolved(val metadata: JavaEnumMetadata) : EnumResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : EnumResolution
    }

    private sealed interface EnumClassResolution {
        data class Resolved(val enumClass: PsiClass) : EnumClassResolution
        data class Failed(val failure: JavaAnnotationSourceCaptureFailure) : EnumClassResolution
    }

    private class CaptureState(
        val project: Project,
        val activeSnapshot: SourceSnapshot,
        private val maxDependentContentLength: Int,
    ) {
        private val snapshotsByFileId = linkedMapOf(activeSnapshot.fileId to activeSnapshot)
        private val additionalAuthorityByFileId = linkedMapOf<SourceFileId, SourceSnapshot>()
        private val dependencySet = linkedSetOf<SourceDependencyEdge>()
        private val resolvingFieldKeys = linkedSetOf<String>()
        private val resolvedFieldValues = linkedMapOf<String, Any>()

        fun snapshotFor(file: com.intellij.psi.PsiFile?): SnapshotResolution {
            val virtualFile = file?.virtualFile
                ?: return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            val fileId = SourceFileId("vfs:${virtualFile.url}")
            if (fileId == activeSnapshot.fileId) {
                return SnapshotResolution.Resolved(activeSnapshot)
            }

            val captured = when (
                val result = DependentMapperSourceSnapshotAdapter.capture(virtualFile, maxDependentContentLength)
            ) {
                is DependentMapperSourceCaptureResult.Captured -> result.snapshot
                DependentMapperSourceCaptureResult.SourceChangedDuringCapture -> {
                    return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                }
                is DependentMapperSourceCaptureResult.ContentTooLarge,
                DependentMapperSourceCaptureResult.InvalidSource,
                DependentMapperSourceCaptureResult.UnreadableSource -> {
                    return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
                }
            }

            val existing = snapshotsByFileId[captured.fileId]
            if (existing != null) {
                if (existing == captured || isStableVfsToDocumentMaterialization(existing, captured, virtualFile)) {
                    return SnapshotResolution.Resolved(existing)
                }
                return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            snapshotsByFileId[captured.fileId] = captured
            return SnapshotResolution.Resolved(captured)
        }

        private fun isStableVfsToDocumentMaterialization(
            existing: SourceSnapshot,
            captured: SourceSnapshot,
            virtualFile: com.intellij.openapi.vfs.VirtualFile,
        ): Boolean {
            if (existing.content != captured.content) return false
            val vfsStamp = existing.revision.value.removePrefix("vfs:")
                .takeIf { existing.revision.value.startsWith("vfs:") }
                ?.toLongOrNull()
                ?: return false
            val capturedDocumentStamp = captured.revision.value.removePrefix("document:")
                .takeIf { captured.revision.value.startsWith("document:") }
                ?.toLongOrNull()
                ?: return false
            if (virtualFile.modificationStamp != vfsStamp) return false

            val fileDocumentManager = FileDocumentManager.getInstance()
            val document = fileDocumentManager.getCachedDocument(virtualFile) ?: return false
            val documentManager = PsiDocumentManager.getInstance(project)
            if (
                fileDocumentManager.isDocumentUnsaved(document) ||
                !documentManager.isCommitted(document) ||
                document.modificationStamp != capturedDocumentStamp
            ) {
                return false
            }

            val documentStampBeforeRead = document.modificationStamp
            val documentContent = document.immutableCharSequence.toString()
            val documentStampAfterRead = document.modificationStamp
            return documentStampBeforeRead == capturedDocumentStamp &&
                documentStampAfterRead == capturedDocumentStamp &&
                virtualFile.modificationStamp == vfsStamp &&
                documentContent == existing.content &&
                !fileDocumentManager.isDocumentUnsaved(document) &&
                documentManager.isCommitted(document)
        }

        private fun fieldMatchesSnapshot(field: PsiField, snapshot: SourceSnapshot): Boolean {
            val containingFile = field.containingFile ?: return false
            return containingFile.text == snapshot.content && rangeMatchesSnapshot(field, snapshot)
        }

        fun authoritativeField(initialField: PsiField): FieldResolution {
            val containingClassName = initialField.containingClass?.qualifiedName
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
            val fieldName = initialField.name
            val initialFile = initialField.containingFile
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            val virtualFile = initialFile.virtualFile
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)

            val capturedBeforeSynchronization = when (val result = snapshotFor(initialFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return FieldResolution.Failed(result.failure)
            }

            val fileDocumentManager = FileDocumentManager.getInstance()
            val cachedDocument = fileDocumentManager.getCachedDocument(virtualFile)
            if (cachedDocument == null) {
                if (!fieldMatchesSnapshot(initialField, capturedBeforeSynchronization)) {
                    return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return FieldResolution.Resolved(initialField, capturedBeforeSynchronization)
            }

            val documentManager = PsiDocumentManager.getInstance(project)
            if (documentManager.isCommitted(cachedDocument) && !fileDocumentManager.isDocumentUnsaved(cachedDocument)) {
                if (!fieldMatchesSnapshot(initialField, capturedBeforeSynchronization)) {
                    return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return FieldResolution.Resolved(initialField, capturedBeforeSynchronization)
            }
            if (!documentManager.isCommitted(cachedDocument)) {
                documentManager.commitDocument(cachedDocument)
            }
            val synchronizedFile = documentManager.getPsiFile(cachedDocument)
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            val capturedAfterSynchronization = when (val result = snapshotFor(synchronizedFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return FieldResolution.Failed(result.failure)
            }
            if (capturedBeforeSynchronization != capturedAfterSynchronization) {
                return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            if (synchronizedFile.text != capturedBeforeSynchronization.content) {
                return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            val containingClass = PsiTreeUtil.findChildrenOfType(synchronizedFile, PsiClass::class.java)
                .singleOrNull { it.qualifiedName == containingClassName }
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
            val field = containingClass.fields.singleOrNull { it.name == fieldName }
                ?: return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_ANNOTATION_VALUE)
            if (!rangeMatchesSnapshot(field, capturedBeforeSynchronization)) {
                return FieldResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            return FieldResolution.Resolved(field, capturedBeforeSynchronization)
        }

        fun authoritativeSuperType(initialSuperType: PsiClass): EnumClassResolution {
            val qualifiedName = initialSuperType.qualifiedName
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            val initialFile = initialSuperType.containingFile
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            val virtualFile = initialFile.virtualFile
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)

            val capturedBefore = when (val result = captureAdditionalAuthoritySnapshot(initialFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return EnumClassResolution.Failed(result.failure)
            }

            val fileDocumentManager = FileDocumentManager.getInstance()
            val cachedDocument = fileDocumentManager.getCachedDocument(virtualFile)
            if (cachedDocument == null) {
                if (initialFile.text != capturedBefore.content || !rangeMatchesSnapshot(initialSuperType, capturedBefore)) {
                    return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return EnumClassResolution.Resolved(initialSuperType)
            }

            val documentManager = PsiDocumentManager.getInstance(project)
            if (documentManager.isCommitted(cachedDocument) && !fileDocumentManager.isDocumentUnsaved(cachedDocument)) {
                if (initialFile.text != capturedBefore.content || !rangeMatchesSnapshot(initialSuperType, capturedBefore)) {
                    return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return EnumClassResolution.Resolved(initialSuperType)
            }
            if (!documentManager.isCommitted(cachedDocument)) {
                documentManager.commitDocument(cachedDocument)
            }
            val synchronizedFile = documentManager.getPsiFile(cachedDocument)
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            val capturedAfter = when (val result = captureAdditionalAuthoritySnapshot(synchronizedFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return EnumClassResolution.Failed(result.failure)
            }
            if (capturedBefore != capturedAfter) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            if (synchronizedFile.text != capturedBefore.content) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            val resolvedSuper = PsiTreeUtil.findChildrenOfType(synchronizedFile, PsiClass::class.java)
                .singleOrNull { it.qualifiedName == qualifiedName }
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            if (!rangeMatchesSnapshot(resolvedSuper, capturedBefore)) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            return EnumClassResolution.Resolved(resolvedSuper)
        }

        fun authoritativeEnumClass(initialEnumClass: PsiClass): EnumClassResolution {
            val qualifiedName = initialEnumClass.qualifiedName
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            val initialFile = initialEnumClass.containingFile
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            val virtualFile = initialFile.virtualFile
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)

            val capturedBefore = when (val result = captureAdditionalAuthoritySnapshot(initialFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return EnumClassResolution.Failed(result.failure)
            }

            val fileDocumentManager = FileDocumentManager.getInstance()
            val cachedDocument = fileDocumentManager.getCachedDocument(virtualFile)
            if (cachedDocument == null) {
                if (initialFile.text != capturedBefore.content || !rangeMatchesSnapshot(initialEnumClass, capturedBefore)) {
                    return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return EnumClassResolution.Resolved(initialEnumClass)
            }

            val documentManager = PsiDocumentManager.getInstance(project)
            if (documentManager.isCommitted(cachedDocument) && !fileDocumentManager.isDocumentUnsaved(cachedDocument)) {
                if (initialFile.text != capturedBefore.content || !rangeMatchesSnapshot(initialEnumClass, capturedBefore)) {
                    return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                return EnumClassResolution.Resolved(initialEnumClass)
            }
            if (!documentManager.isCommitted(cachedDocument)) {
                documentManager.commitDocument(cachedDocument)
            }
            val synchronizedFile = documentManager.getPsiFile(cachedDocument)
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            val capturedAfter = when (val result = captureAdditionalAuthoritySnapshot(synchronizedFile)) {
                is SnapshotResolution.Resolved -> result.snapshot
                is SnapshotResolution.Failed -> return EnumClassResolution.Failed(result.failure)
            }
            if (capturedBefore != capturedAfter) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            if (synchronizedFile.text != capturedBefore.content) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            val resolvedEnum = PsiTreeUtil.findChildrenOfType(synchronizedFile, PsiClass::class.java)
                .singleOrNull { it.qualifiedName == qualifiedName && it.isEnum }
                ?: return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            if (!rangeMatchesSnapshot(resolvedEnum, capturedBefore)) {
                return EnumClassResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_PSI_MISMATCH)
            }
            return EnumClassResolution.Resolved(resolvedEnum)
        }

        private fun captureAdditionalAuthoritySnapshot(file: com.intellij.psi.PsiFile?): SnapshotResolution {
            val virtualFile = file?.virtualFile
                ?: return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            val fileId = SourceFileId("vfs:${virtualFile.url}")
            snapshotsByFileId[fileId]?.let { return SnapshotResolution.Resolved(it) }

            val captured = when (
                val result = DependentMapperSourceSnapshotAdapter.capture(virtualFile, maxDependentContentLength)
            ) {
                is DependentMapperSourceCaptureResult.Captured -> result.snapshot
                DependentMapperSourceCaptureResult.SourceChangedDuringCapture ->
                    return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                is DependentMapperSourceCaptureResult.ContentTooLarge,
                DependentMapperSourceCaptureResult.InvalidSource,
                DependentMapperSourceCaptureResult.UnreadableSource,
                -> return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.DEPENDENT_SOURCE_UNAVAILABLE)
            }

            val existing = additionalAuthorityByFileId[captured.fileId]
            if (existing != null) {
                if (existing == captured || isStableVfsToDocumentMaterialization(existing, captured, virtualFile)) {
                    return SnapshotResolution.Resolved(existing)
                }
                return SnapshotResolution.Failed(JavaAnnotationSourceCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            additionalAuthorityByFileId[captured.fileId] = captured
            return SnapshotResolution.Resolved(captured)
        }

        fun snapshot(fileId: SourceFileId): SourceSnapshot? = snapshotsByFileId[fileId]

        fun addDependency(edge: SourceDependencyEdge) {
            dependencySet += edge
        }

        fun snapshots(): List<SourceSnapshot> = snapshotsByFileId.values.toList()

        fun additionalAuthoritySnapshots(): List<SourceSnapshot> =
            additionalAuthorityByFileId.values.filterNot { it.fileId in snapshotsByFileId }

        fun dependencies(): List<SourceDependencyEdge> = dependencySet.toList()

        fun beginResolvingField(key: String): Boolean = resolvingFieldKeys.add(key)

        fun endResolvingField(key: String) {
            resolvingFieldKeys.remove(key)
        }

        fun resolvedFieldValue(key: String): Any? = resolvedFieldValues[key]

        fun rememberFieldValue(key: String, value: Any) {
            resolvedFieldValues[key] = value
        }
    }
}
