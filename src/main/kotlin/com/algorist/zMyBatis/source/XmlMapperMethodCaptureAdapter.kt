package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.core.source.SourceRange
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.search.GlobalSearchScope

sealed interface XmlMapperMethodCaptureResult {
    data class Captured(val capture: XmlMapperMethodCapture) : XmlMapperMethodCaptureResult

    data class Failed(val failure: XmlMapperMethodCaptureFailure) : XmlMapperMethodCaptureResult
}

enum class XmlMapperMethodCaptureFailure {
    UNRESOLVED_MAPPER_TYPE,
    AMBIGUOUS_MAPPER_TYPE,
    UNSUPPORTED_MAPPER_TYPE,
    MISSING_METHOD,
    AMBIGUOUS_METHOD,
    UNSUPPORTED_METHOD_FORM,
    UNSUPPORTED_SPECIAL_PARAMETER,
    UNRESOLVED_PARAMETER_TYPE,
    UNRESOLVED_PARAM_ALIAS,
    MAPPER_SOURCE_UNAVAILABLE,
    MAPPER_SOURCE_TOO_LARGE,
    SOURCE_CHANGED_DURING_CAPTURE,
    SOURCE_PSI_MISMATCH,
}

/**
 * Associates one canonical XML statement with one exact Java mapper method.
 *
 * PSI is used only inside this host adapter. The result contains immutable core/JDK source evidence
 * and declaration-ordered parameter metadata; no caller-input alias semantics are inferred here.
 */
object XmlMapperMethodCaptureAdapter {
    private const val DEFAULT_MAX_SOURCE_LENGTH = 2 * 1024 * 1024
    private const val PARAM_ANNOTATION = "org.apache.ibatis.annotations.Param"
    private val specialParameterTypes = setOf(
        "org.apache.ibatis.session.RowBounds",
        "org.apache.ibatis.session.ResultHandler",
    )

    fun capture(
        project: Project,
        statementId: XmlStatementId,
        maxSourceLength: Int = DEFAULT_MAX_SOURCE_LENGTH,
    ): XmlMapperMethodCaptureResult = capture(
        project = project,
        statementId = statementId,
        maxSourceLength = maxSourceLength,
        sourceCapture = DependentMapperSourceSnapshotAdapter::capture,
    )

    internal fun capture(
        project: Project,
        statementId: XmlStatementId,
        maxSourceLength: Int,
        sourceCapture: (VirtualFile, Int) -> DependentMapperSourceCaptureResult,
    ): XmlMapperMethodCaptureResult {
        require(maxSourceLength in 1 until Int.MAX_VALUE) {
            "max source length must be positive and leave room for the overflow probe"
        }

        val virtualFile = when (
            val source = ReadAction.computeBlocking<MapperSourceResolution, RuntimeException> {
                resolveMapperSource(project, statementId.namespace)
            }
        ) {
            is MapperSourceResolution.Resolved -> source.virtualFile
            is MapperSourceResolution.Failed -> return failed(source.failure)
        }

        val beforeSynchronization = when (
            val result = sourceCapture(virtualFile, maxSourceLength)
        ) {
            is DependentMapperSourceCaptureResult.Captured -> result.snapshot
            is DependentMapperSourceCaptureResult.ContentTooLarge -> {
                return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE)
            }
            DependentMapperSourceCaptureResult.SourceChangedDuringCapture -> {
                return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            DependentMapperSourceCaptureResult.InvalidSource,
            DependentMapperSourceCaptureResult.UnreadableSource,
            -> return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
        }

        synchronizeCachedDocument(project, virtualFile)

        val afterSynchronization = when (
            val result = sourceCapture(virtualFile, maxSourceLength)
        ) {
            is DependentMapperSourceCaptureResult.Captured -> result.snapshot
            is DependentMapperSourceCaptureResult.ContentTooLarge -> {
                return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE)
            }
            DependentMapperSourceCaptureResult.SourceChangedDuringCapture -> {
                return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            DependentMapperSourceCaptureResult.InvalidSource,
            DependentMapperSourceCaptureResult.UnreadableSource,
            -> return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
        }
        if (beforeSynchronization != afterSynchronization) {
            return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
        }

        // Discover project-source enum files referenced by method parameters, synchronize their
        // cached documents, and capture snapshots before entering the final read action so enum
        // edits are caught by freshness revalidation.
        val enumVirtualFiles = ReadAction.computeBlocking<List<VirtualFile>, RuntimeException> {
            collectParameterEnumVirtualFiles(project, statementId, virtualFile)
        }
        val enumSnapshotsByVirtualFile = LinkedHashMap<VirtualFile, SourceSnapshot>()
        for (enumFile in enumVirtualFiles) {
            if (enumFile == virtualFile || enumFile in enumSnapshotsByVirtualFile) continue
            val enumBefore = when (val res = sourceCapture(enumFile, maxSourceLength)) {
                is DependentMapperSourceCaptureResult.Captured -> res.snapshot
                is DependentMapperSourceCaptureResult.ContentTooLarge ->
                    return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE)
                DependentMapperSourceCaptureResult.SourceChangedDuringCapture ->
                    return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                DependentMapperSourceCaptureResult.InvalidSource,
                DependentMapperSourceCaptureResult.UnreadableSource,
                -> return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
            }
            synchronizeCachedDocument(project, enumFile)
            val enumAfter = when (val res = sourceCapture(enumFile, maxSourceLength)) {
                is DependentMapperSourceCaptureResult.Captured -> res.snapshot
                is DependentMapperSourceCaptureResult.ContentTooLarge ->
                    return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE)
                DependentMapperSourceCaptureResult.SourceChangedDuringCapture ->
                    return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                DependentMapperSourceCaptureResult.InvalidSource,
                DependentMapperSourceCaptureResult.UnreadableSource,
                -> return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
            }
            if (enumBefore != enumAfter) {
                return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
            }
            enumSnapshotsByVirtualFile[enumFile] = enumAfter
        }

        return ReadAction.computeBlocking<XmlMapperMethodCaptureResult, RuntimeException> {
            captureCommittedMapperMethod(
                project = project,
                statementId = statementId,
                virtualFile = virtualFile,
                snapshot = afterSynchronization,
                enumSnapshotsByVirtualFile = enumSnapshotsByVirtualFile,
            )
        }
    }

    private fun collectParameterEnumVirtualFiles(
        project: Project,
        statementId: XmlStatementId,
        mapperVirtualFile: VirtualFile,
    ): List<VirtualFile> {
        val mapperClass = (resolveMapperClass(project, statementId.namespace) as? MapperClassResolution.Resolved)
            ?.mapperClass ?: return emptyList()
        if (!mapperClass.isInterface) return emptyList()
        val mapperFile = mapperClass.containingFile as? PsiJavaFile ?: return emptyList()
        if (mapperFile.virtualFile != mapperVirtualFile) return emptyList()
        val method = (resolveMethod(mapperClass, statementId.statementId) as? MethodResolution.Resolved)
            ?.method ?: return emptyList()
        val files = linkedSetOf<VirtualFile>()
        for (parameter in method.parameterList.parameters) {
            val resolved = (parameter.type as? PsiClassType)?.resolve() ?: continue
            if (!resolved.isEnum) continue
            if (JavaAnnotationSourceCaptureAdapter.isEditableJavaSourceEnum(resolved)) {
                val enumJavaFile = resolved.containingFile as? PsiJavaFile ?: continue
                val enumVf = enumJavaFile.virtualFile ?: continue
                if (enumVf != mapperVirtualFile) {
                    files += enumVf
                }
            }
            for (superType in JavaAnnotationSourceCaptureAdapter.collectEditableJavaSuperTypes(resolved)) {
                val superJavaFile = superType.containingFile as? PsiJavaFile ?: continue
                val superVf = superJavaFile.virtualFile ?: continue
                if (superVf != mapperVirtualFile) {
                    files += superVf
                }
            }
        }
        return files.toList()
    }

    private fun synchronizeCachedDocument(
        project: Project,
        virtualFile: VirtualFile,
    ) {
        val synchronize = {
            val document = FileDocumentManager.getInstance().getCachedDocument(virtualFile)
            if (document != null) {
                val documentManager = PsiDocumentManager.getInstance(project)
                if (!documentManager.isCommitted(document)) {
                    documentManager.commitDocument(document)
                }
            }
        }

        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            synchronize()
        } else {
            application.invokeAndWait(synchronize)
        }
    }

    private fun resolveMapperSource(
        project: Project,
        qualifiedName: String,
    ): MapperSourceResolution {
        val mapperClass = when (val resolution = resolveMapperClass(project, qualifiedName)) {
            is MapperClassResolution.Resolved -> resolution.mapperClass
            is MapperClassResolution.Failed -> return MapperSourceResolution.Failed(resolution.failure)
        }
        if (!mapperClass.isInterface) {
            return MapperSourceResolution.Failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_MAPPER_TYPE)
        }
        val mapperFile = mapperClass.containingFile as? PsiJavaFile
            ?: return MapperSourceResolution.Failed(
                XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE,
            )
        val virtualFile = mapperFile.virtualFile
            ?: return MapperSourceResolution.Failed(
                XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE,
            )
        return MapperSourceResolution.Resolved(virtualFile)
    }

    private fun captureCommittedMapperMethod(
        project: Project,
        statementId: XmlStatementId,
        virtualFile: VirtualFile,
        snapshot: SourceSnapshot,
        enumSnapshotsByVirtualFile: Map<VirtualFile, SourceSnapshot>,
    ): XmlMapperMethodCaptureResult {
        val mapperClass = when (
            val resolution = resolveMapperClass(project, statementId.namespace)
        ) {
            is MapperClassResolution.Resolved -> resolution.mapperClass
            is MapperClassResolution.Failed -> return failed(resolution.failure)
        }
        if (!mapperClass.isInterface) {
            return failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_MAPPER_TYPE)
        }
        val mapperFile = mapperClass.containingFile as? PsiJavaFile
            ?: return failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
        if (
            mapperFile.virtualFile != virtualFile ||
            mapperFile.text != snapshot.content
        ) {
            return failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
        }

        val method = when (
            val resolution = resolveMethod(mapperClass, statementId.statementId)
        ) {
            is MethodResolution.Resolved -> resolution.method
            is MethodResolution.Failed -> return failed(resolution.failure)
        }
        if (
            method.hasModifierProperty(PsiModifier.STATIC) ||
            method.hasModifierProperty(PsiModifier.DEFAULT) ||
            method.hasModifierProperty(PsiModifier.PRIVATE)
        ) {
            return failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_METHOD_FORM)
        }

        val methodRange = method.textRange
        if (
            methodRange.startOffset < 0 ||
            methodRange.endOffset > snapshot.content.length ||
            snapshot.content.substring(methodRange.startOffset, methodRange.endOffset) != method.text
        ) {
            return failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
        }

        val parameters = mutableListOf<JavaMethodParameterMetadata>()
        val additionalSnapshotsByFileId = linkedMapOf<com.algorist.zMyBatis.core.source.SourceFileId, SourceSnapshot>()
        method.parameterList.parameters.forEachIndexed { index, parameter ->
            if (isSpecialParameter(parameter.type)) {
                return failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_SPECIAL_PARAMETER)
            }
            val typeIdentity = parameterTypeIdentity(parameter.type)
                ?: return failed(XmlMapperMethodCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            val paramAlias = parameter.getAnnotation(PARAM_ANNOTATION)?.let { annotation ->
                val value = annotation.findAttributeValue("value") as? PsiLiteralExpression
                    ?: return failed(XmlMapperMethodCaptureFailure.UNRESOLVED_PARAM_ALIAS)
                (value.value as? String)
                    ?.takeIf(String::isNotBlank)
                    ?: return failed(XmlMapperMethodCaptureFailure.UNRESOLVED_PARAM_ALIAS)
            }
            val enumMeta = when (
                val enumRes = captureEnumMetadata(
                    type = parameter.type,
                    mapperVirtualFile = virtualFile,
                    mapperSnapshot = snapshot,
                    enumSnapshotsByVirtualFile = enumSnapshotsByVirtualFile,
                )
            ) {
                is EnumCaptureResult.None -> null
                is EnumCaptureResult.Captured -> {
                    enumRes.additionalSnapshots.forEach { snap ->
                        additionalSnapshotsByFileId[snap.fileId] = snap
                    }
                    enumRes.metadata
                }
                is EnumCaptureResult.Failed -> return failed(enumRes.failure)
            }
            parameters += JavaMethodParameterMetadata(
                index = index,
                sourceName = parameter.name.takeIf(String::isNotBlank),
                typeIdentity = typeIdentity,
                myBatisParamAlias = paramAlias,
                enumMetadata = enumMeta,
            )
        }

        return XmlMapperMethodCaptureResult.Captured(
            XmlMapperMethodCapture(
                statementId = statementId,
                mapperSource = snapshot,
                methodSourceRange = SourceRange(methodRange.startOffset, methodRange.endOffset),
                parameters = parameters,
                additionalSourceSnapshots = additionalSnapshotsByFileId.values.toList(),
            ),
        )
    }

    private fun resolveMapperClass(
        project: Project,
        qualifiedName: String,
    ): MapperClassResolution {
        val candidates = JavaPsiFacade.getInstance(project)
            .findClasses(qualifiedName, GlobalSearchScope.projectScope(project))
            .toList()
        return when (candidates.size) {
            0 -> MapperClassResolution.Failed(XmlMapperMethodCaptureFailure.UNRESOLVED_MAPPER_TYPE)
            1 -> MapperClassResolution.Resolved(candidates.single())
            else -> MapperClassResolution.Failed(XmlMapperMethodCaptureFailure.AMBIGUOUS_MAPPER_TYPE)
        }
    }

    private fun resolveMethod(
        mapperClass: PsiClass,
        methodName: String,
    ): MethodResolution {
        val methods = mapperClass.findMethodsByName(methodName, false).toList()
        return when (methods.size) {
            0 -> MethodResolution.Failed(XmlMapperMethodCaptureFailure.MISSING_METHOD)
            1 -> MethodResolution.Resolved(methods.single())
            else -> MethodResolution.Failed(XmlMapperMethodCaptureFailure.AMBIGUOUS_METHOD)
        }
    }

    private fun isSpecialParameter(type: PsiType): Boolean {
        val resolved = (type as? PsiClassType)?.resolve() ?: return false
        return isSpecialParameterClass(resolved, mutableSetOf())
    }

    private fun isSpecialParameterClass(
        psiClass: PsiClass,
        visited: MutableSet<PsiClass>,
    ): Boolean {
        if (!visited.add(psiClass)) return false
        if (psiClass.qualifiedName in specialParameterTypes) return true
        return psiClass.supers.any { superClass ->
            isSpecialParameterClass(superClass, visited)
        }
    }

    private fun parameterTypeIdentity(type: PsiType): JavaTypeIdentity? {
        if (!isResolvableType(type)) return null
        return type.canonicalText.takeIf(String::isNotBlank)?.let(::JavaTypeIdentity)
    }

    private fun captureEnumMetadata(
        type: PsiType,
        mapperVirtualFile: VirtualFile,
        mapperSnapshot: SourceSnapshot,
        enumSnapshotsByVirtualFile: Map<VirtualFile, SourceSnapshot>,
    ): EnumCaptureResult {
        val psiClass = (type as? PsiClassType)?.resolve() ?: return EnumCaptureResult.None
        if (!psiClass.isEnum) return EnumCaptureResult.None

        val snapshots = LinkedHashMap<com.algorist.zMyBatis.core.source.SourceFileId, SourceSnapshot>()
        val sourceTypes = buildList {
            if (JavaAnnotationSourceCaptureAdapter.isEditableJavaSourceEnum(psiClass)) {
                add(psiClass)
            }
            addAll(JavaAnnotationSourceCaptureAdapter.collectEditableJavaSuperTypes(psiClass))
        }
        for (sourceType in sourceTypes) {
            val sourceJavaFile = sourceType.containingFile as PsiJavaFile
            val sourceVf = sourceJavaFile.virtualFile
                ?: return EnumCaptureResult.Failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
            if (sourceVf == mapperVirtualFile) {
                if (sourceJavaFile.text != mapperSnapshot.content) {
                    return EnumCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
                }
            } else {
                val typeSnapshot = enumSnapshotsByVirtualFile[sourceVf]
                    ?: return EnumCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                if (sourceJavaFile.text != typeSnapshot.content) {
                    return EnumCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                snapshots[typeSnapshot.fileId] = typeSnapshot
            }
        }

        val constants = psiClass.fields
            .filterIsInstance<PsiEnumConstant>()
            .mapNotNull { it.name.takeIf(String::isNotBlank) }
            .distinct()
        return EnumCaptureResult.Captured(
            metadata = JavaEnumMetadata(
                constantNames = constants,
                overridesToString = JavaAnnotationSourceCaptureAdapter.enumOverridesToString(psiClass),
                definesNamePropertyGetter = JavaAnnotationSourceCaptureAdapter.enumDefinesPropertyGetter(
                    psiClass,
                    "getName",
                    "isName",
                ),
                definesOrdinalPropertyGetter = JavaAnnotationSourceCaptureAdapter.enumDefinesPropertyGetter(
                    psiClass,
                    "getOrdinal",
                    "isOrdinal",
                ),
            ),
            additionalSnapshots = snapshots.values.toList(),
        )
    }

    private sealed interface EnumCaptureResult {
        data object None : EnumCaptureResult
        data class Captured(
            val metadata: JavaEnumMetadata,
            val additionalSnapshots: List<SourceSnapshot>,
        ) : EnumCaptureResult
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : EnumCaptureResult
    }

    private fun isResolvableType(type: PsiType): Boolean = when (type) {
        is PsiPrimitiveType -> true
        is PsiArrayType -> isResolvableType(type.componentType)
        is PsiWildcardType -> type.bound?.let(::isResolvableType) ?: true
        is PsiClassType -> type.resolve() != null && type.parameters.all(::isResolvableType)
        else -> false
    }

    private fun failed(failure: XmlMapperMethodCaptureFailure): XmlMapperMethodCaptureResult =
        XmlMapperMethodCaptureResult.Failed(failure)

    private sealed interface MapperSourceResolution {
        data class Resolved(val virtualFile: VirtualFile) : MapperSourceResolution
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : MapperSourceResolution
    }

    private sealed interface MapperClassResolution {
        data class Resolved(val mapperClass: PsiClass) : MapperClassResolution
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : MapperClassResolution
    }

    private sealed interface MethodResolution {
        data class Resolved(val method: PsiMethod) : MethodResolution
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : MethodResolution
    }
}
