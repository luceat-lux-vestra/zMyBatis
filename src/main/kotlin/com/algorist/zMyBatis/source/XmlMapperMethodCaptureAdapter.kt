package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.source.JavaDtoProperties
import com.algorist.zMyBatis.core.source.JavaEnumMetadata
import com.algorist.zMyBatis.core.source.JavaMethodParameterMetadata
import com.algorist.zMyBatis.core.source.SourceSnapshot
import com.algorist.zMyBatis.core.source.XmlMapperMethodCapture
import com.algorist.zMyBatis.core.source.XmlStatementId
import com.algorist.zMyBatis.core.source.SourceRange
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiType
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

        val beforeSynchronization = when (val result = sourceCapture(virtualFile, maxSourceLength)) {
            is DependentMapperSourceCaptureResult.Captured -> result.snapshot
            else -> return failed(mapDependentCaptureFailure(result))
        }
        synchronizeCachedDocument(project, virtualFile)
        val afterSynchronization = when (val result = sourceCapture(virtualFile, maxSourceLength)) {
            is DependentMapperSourceCaptureResult.Captured -> result.snapshot
            else -> return failed(mapDependentCaptureFailure(result))
        }
        if (beforeSynchronization != afterSynchronization) {
            return failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
        }

        val parameterSnapshots = when (
            val sources = captureSynchronizedParameterSnapshots(
                project,
                virtualFile,
                statementId,
                maxSourceLength,
                sourceCapture,
            )
        ) {
            is ParameterSnapshotsOutcome.Ready -> sources.snapshots
            is ParameterSnapshotsOutcome.Failed -> return failed(sources.failure)
        }

        return ReadAction.computeBlocking<XmlMapperMethodCaptureResult, RuntimeException> {
            captureCommittedMapperMethod(
                project = project,
                statementId = statementId,
                virtualFile = virtualFile,
                snapshot = afterSynchronization,
                parameterSnapshots = parameterSnapshots,
            )
        }
    }

    private sealed interface SynchronizedSnapshotOutcome {
        data class Ready(val snapshot: SourceSnapshot) : SynchronizedSnapshotOutcome
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : SynchronizedSnapshotOutcome
    }

    private sealed interface ParameterSnapshotsOutcome {
        data class Ready(val snapshots: Map<VirtualFile, SourceSnapshot>) : ParameterSnapshotsOutcome
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : ParameterSnapshotsOutcome
    }

    private fun captureSynchronizedParameterSnapshots(
        project: Project,
        mapperVirtualFile: VirtualFile,
        statementId: XmlStatementId,
        maxSourceLength: Int,
        sourceCapture: (VirtualFile, Int) -> DependentMapperSourceCaptureResult,
    ): ParameterSnapshotsOutcome {
        val snapshots = LinkedHashMap<VirtualFile, SourceSnapshot>()
        // Committing an enum or interface may reveal another editable parent in PSI.
        // Capture each file once and keep the final committed hierarchy check authoritative.
        while (true) {
            ProgressManager.checkCanceled()
            val pending = ReadAction.computeBlocking<List<VirtualFile>, RuntimeException> {
                collectParameterVirtualFiles(project, statementId, mapperVirtualFile)
            }.filterNot { it == mapperVirtualFile || it in snapshots }
            if (pending.isEmpty()) return ParameterSnapshotsOutcome.Ready(snapshots)
            for (enumFile in pending) {
                when (val res = captureSynchronizedSnapshot(project, enumFile, maxSourceLength, sourceCapture)) {
                    is SynchronizedSnapshotOutcome.Ready -> snapshots[enumFile] = res.snapshot
                    is SynchronizedSnapshotOutcome.Failed -> return ParameterSnapshotsOutcome.Failed(res.failure)
                }
            }
        }
    }

    private fun captureSynchronizedSnapshot(
        project: Project,
        virtualFile: VirtualFile,
        maxSourceLength: Int,
        sourceCapture: (VirtualFile, Int) -> DependentMapperSourceCaptureResult,
    ): SynchronizedSnapshotOutcome {
        val before = when (val res = sourceCapture(virtualFile, maxSourceLength)) {
            is DependentMapperSourceCaptureResult.Captured -> res.snapshot
            else -> return SynchronizedSnapshotOutcome.Failed(mapDependentCaptureFailure(res))
        }
        synchronizeCachedDocument(project, virtualFile)
        val after = when (val res = sourceCapture(virtualFile, maxSourceLength)) {
            is DependentMapperSourceCaptureResult.Captured -> res.snapshot
            else -> return SynchronizedSnapshotOutcome.Failed(mapDependentCaptureFailure(res))
        }
        return if (before == after) {
            SynchronizedSnapshotOutcome.Ready(after)
        } else {
            SynchronizedSnapshotOutcome.Failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
        }
    }

    private fun mapDependentCaptureFailure(
        result: DependentMapperSourceCaptureResult,
    ): XmlMapperMethodCaptureFailure = when (result) {
        is DependentMapperSourceCaptureResult.ContentTooLarge ->
            XmlMapperMethodCaptureFailure.MAPPER_SOURCE_TOO_LARGE
        DependentMapperSourceCaptureResult.SourceChangedDuringCapture ->
            XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE
        DependentMapperSourceCaptureResult.InvalidSource,
        DependentMapperSourceCaptureResult.UnreadableSource,
        is DependentMapperSourceCaptureResult.Captured,
        -> XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE
    }

    private fun collectParameterVirtualFiles(
        project: Project,
        statementId: XmlStatementId,
        mapperVirtualFile: VirtualFile,
    ): List<VirtualFile> {
        val method = resolveMapperInterfaceMethod(project, statementId, mapperVirtualFile) ?: return emptyList()
        val files = linkedSetOf<VirtualFile>()
        for (parameter in method.parameterList.parameters) {
            collectFilesForParameter(parameter, mapperVirtualFile, files)
        }
        return files.toList()
    }

    private fun resolveMapperInterfaceMethod(
        project: Project,
        statementId: XmlStatementId,
        mapperVirtualFile: VirtualFile,
    ): PsiMethod? {
        val mapperClass = (resolveMapperClass(project, statementId.namespace) as? MapperClassResolution.Resolved)
            ?.mapperClass ?: return null
        if (!mapperClass.isInterface) return null
        val mapperFile = mapperClass.containingFile as? PsiJavaFile ?: return null
        if (mapperFile.virtualFile != mapperVirtualFile) return null
        return (resolveMethod(mapperClass, statementId.statementId) as? MethodResolution.Resolved)?.method
    }

    private fun collectFilesForParameter(
        parameter: com.intellij.psi.PsiParameter,
        mapperVirtualFile: VirtualFile,
        sink: MutableSet<VirtualFile>,
    ) {
        val resolved = (parameter.type as? PsiClassType)?.resolve() ?: return
        for (type in parameterSources(resolved)) {
            if (JavaAnnotationSourceCaptureAdapter.isEditableJavaSource(type)) {
                addContainingJavaVirtualFile(type, mapperVirtualFile, sink)
            }
        }
    }

    private fun addContainingJavaVirtualFile(
        psiClass: PsiClass,
        mapperVirtualFile: VirtualFile,
        sink: MutableSet<VirtualFile>,
    ) {
        val virtualFile = (psiClass.containingFile as? PsiJavaFile)?.virtualFile ?: return
        if (virtualFile != mapperVirtualFile) sink += virtualFile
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
        parameterSnapshots: Map<VirtualFile, SourceSnapshot>,
    ): XmlMapperMethodCaptureResult {
        val method = when (
            val resolved = resolveCommittedInterfaceMethod(project, statementId, virtualFile, snapshot)
        ) {
            is CommittedMethodOutcome.Ready -> resolved.method
            is CommittedMethodOutcome.Failed -> return failed(resolved.failure)
        }
        val methodRange = method.textRange
        if (
            methodRange.startOffset < 0 ||
            methodRange.endOffset > snapshot.content.length ||
            snapshot.content.substring(methodRange.startOffset, methodRange.endOffset) != method.text
        ) {
            return failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
        }
        val (parameters, additionalSnapshots) = when (
            val captured = captureCommittedParameters(method, virtualFile, snapshot, parameterSnapshots)
        ) {
            is CommittedParametersOutcome.Ready -> captured.parameters to captured.additionalSnapshots
            is CommittedParametersOutcome.Failed -> return failed(captured.failure)
        }
        return XmlMapperMethodCaptureResult.Captured(
            XmlMapperMethodCapture(
                statementId = statementId,
                mapperSource = snapshot,
                methodSourceRange = SourceRange(methodRange.startOffset, methodRange.endOffset),
                parameters = parameters,
                additionalSourceSnapshots = additionalSnapshots,
            ),
        )
    }

    private sealed interface CommittedMethodOutcome {
        data class Ready(val method: PsiMethod) : CommittedMethodOutcome
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : CommittedMethodOutcome
    }

    private sealed interface CommittedParametersOutcome {
        data class Ready(
            val parameters: List<JavaMethodParameterMetadata>,
            val additionalSnapshots: List<SourceSnapshot>,
        ) : CommittedParametersOutcome
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : CommittedParametersOutcome
    }

    private fun resolveCommittedInterfaceMethod(
        project: Project,
        statementId: XmlStatementId,
        virtualFile: VirtualFile,
        snapshot: SourceSnapshot,
    ): CommittedMethodOutcome {
        val mapperClass = when (val resolution = resolveMapperClass(project, statementId.namespace)) {
            is MapperClassResolution.Resolved -> resolution.mapperClass
            is MapperClassResolution.Failed -> return CommittedMethodOutcome.Failed(resolution.failure)
        }
        if (!mapperClass.isInterface) {
            return CommittedMethodOutcome.Failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_MAPPER_TYPE)
        }
        val mapperFile = mapperClass.containingFile as? PsiJavaFile
            ?: return CommittedMethodOutcome.Failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
        if (mapperFile.virtualFile != virtualFile || mapperFile.text != snapshot.content) {
            return CommittedMethodOutcome.Failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
        }
        val method = when (val resolution = resolveMethod(mapperClass, statementId.statementId)) {
            is MethodResolution.Resolved -> resolution.method
            is MethodResolution.Failed -> return CommittedMethodOutcome.Failed(resolution.failure)
        }
        if (
            method.hasModifierProperty(PsiModifier.STATIC) ||
            method.hasModifierProperty(PsiModifier.DEFAULT) ||
            method.hasModifierProperty(PsiModifier.PRIVATE)
        ) {
            return CommittedMethodOutcome.Failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_METHOD_FORM)
        }
        return CommittedMethodOutcome.Ready(method)
    }

    private fun captureCommittedParameters(
        method: PsiMethod,
        virtualFile: VirtualFile,
        snapshot: SourceSnapshot,
        parameterSnapshots: Map<VirtualFile, SourceSnapshot>,
    ): CommittedParametersOutcome {
        val parameters = mutableListOf<JavaMethodParameterMetadata>()
        val additionalSnapshotsByFileId = linkedMapOf<com.algorist.zMyBatis.core.source.SourceFileId, SourceSnapshot>()
        method.parameterList.parameters.forEachIndexed { index, parameter ->
            if (isSpecialParameter(parameter.type)) {
                return CommittedParametersOutcome.Failed(XmlMapperMethodCaptureFailure.UNSUPPORTED_SPECIAL_PARAMETER)
            }
            val typeIdentity = parameter.type.mapperParameterTypeIdentity()
                ?: return CommittedParametersOutcome.Failed(XmlMapperMethodCaptureFailure.UNRESOLVED_PARAMETER_TYPE)
            val paramAlias = extractExplicitParamAlias(parameter) {
                return CommittedParametersOutcome.Failed(XmlMapperMethodCaptureFailure.UNRESOLVED_PARAM_ALIAS)
            }
            val capturedType = when (
                val typeResult = captureParameterType(parameter.type, virtualFile, snapshot, parameterSnapshots)
            ) {
                is TypeCaptureResult.None -> null
                is TypeCaptureResult.Captured -> {
                    typeResult.additionalSnapshots.forEach { snap -> additionalSnapshotsByFileId[snap.fileId] = snap }
                    typeResult
                }
                is TypeCaptureResult.Failed -> return CommittedParametersOutcome.Failed(typeResult.failure)
            }
            parameters += JavaMethodParameterMetadata(
                index = index,
                sourceName = parameter.name.takeIf(String::isNotBlank),
                typeIdentity = typeIdentity,
                myBatisParamAlias = paramAlias,
                enumMetadata = capturedType?.enumMetadata,
                dtoProperties = capturedType?.dtoProperties,
            )
        }
        return CommittedParametersOutcome.Ready(parameters, additionalSnapshotsByFileId.values.toList())
    }

    private inline fun extractExplicitParamAlias(
        parameter: com.intellij.psi.PsiParameter,
        onUnresolved: () -> Nothing,
    ): String? {
        val annotation = parameter.getAnnotation(PARAM_ANNOTATION) ?: return null
        val value = annotation.findAttributeValue("value") as? PsiLiteralExpression ?: onUnresolved()
        return (value.value as? String)?.takeIf(String::isNotBlank) ?: onUnresolved()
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

    private fun parameterSources(type: PsiClass): List<PsiClass> = when {
        type.isEnum -> JavaAnnotationSourceCaptureAdapter.enumHierarchy(type)
        // Eligibility can change in an uncommitted document. Discover the
        // editable file first and classify the synchronized declaration later.
        JavaAnnotationSourceCaptureAdapter.isEditableJavaSource(type) -> listOf(type)
        else -> emptyList()
    }

    private fun captureParameterType(
        type: PsiType,
        mapperVirtualFile: VirtualFile,
        mapperSnapshot: SourceSnapshot,
        parameterSnapshots: Map<VirtualFile, SourceSnapshot>,
    ): TypeCaptureResult {
        val psiClass = (type as? PsiClassType)?.resolve() ?: return TypeCaptureResult.None
        val hierarchy = parameterSources(psiClass)
        if (hierarchy.isEmpty()) return TypeCaptureResult.None

        val snapshots = LinkedHashMap<com.algorist.zMyBatis.core.source.SourceFileId, SourceSnapshot>()
        for (sourceType in hierarchy) {
            if (!JavaAnnotationSourceCaptureAdapter.isEditableJavaSource(sourceType)) continue
            val sourceJavaFile = sourceType.containingFile as PsiJavaFile
            val sourceVf = sourceJavaFile.virtualFile
                ?: return TypeCaptureResult.Failed(XmlMapperMethodCaptureFailure.MAPPER_SOURCE_UNAVAILABLE)
            if (sourceVf == mapperVirtualFile) {
                if (sourceJavaFile.text != mapperSnapshot.content) {
                    return TypeCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
                }
            } else {
                val typeSnapshot = parameterSnapshots[sourceVf]
                    ?: return TypeCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_CHANGED_DURING_CAPTURE)
                if (sourceJavaFile.text != typeSnapshot.content) {
                    return TypeCaptureResult.Failed(XmlMapperMethodCaptureFailure.SOURCE_PSI_MISMATCH)
                }
                snapshots[typeSnapshot.fileId] = typeSnapshot
            }
        }

        return TypeCaptureResult.Captured(
            enumMetadata = if (psiClass.isEnum) JavaAnnotationSourceCaptureAdapter.enumMetadata(hierarchy) else null,
            dtoProperties = if (psiClass.isDirectSourceDto()) declaredDtoProperties(psiClass) else null,
            additionalSnapshots = snapshots.values.toList(),
        )
    }

    private sealed interface TypeCaptureResult {
        data object None : TypeCaptureResult
        data class Captured(
            val enumMetadata: JavaEnumMetadata?,
            val dtoProperties: JavaDtoProperties?,
            val additionalSnapshots: List<SourceSnapshot>,
        ) : TypeCaptureResult
        data class Failed(val failure: XmlMapperMethodCaptureFailure) : TypeCaptureResult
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
