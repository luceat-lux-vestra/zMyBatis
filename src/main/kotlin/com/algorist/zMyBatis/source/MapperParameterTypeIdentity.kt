package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.input.JavaParameterTypeContract
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.intellij.psi.CommonClassNames
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.InheritanceUtil

internal fun PsiType.mapperParameterTypeIdentity(): JavaTypeIdentity? {
    if (!isResolvableMapperType(this)) return null
    val canonical = canonicalText.takeIf(String::isNotBlank) ?: return null
    // A custom Map is not a bean. Its key, ordering and lookup semantics cannot be
    // inferred from a DTO-shaped input or safely recovered inside the sandbox.
    if (this is PsiClassType && !JavaParameterTypeContract.isSupportedMap(canonical.substringBefore('<').trim()) &&
        InheritanceUtil.isInheritor(this, CommonClassNames.JAVA_UTIL_MAP)
    ) {
        return null
    }
    return JavaTypeIdentity(canonical)
}

private fun isResolvableMapperType(type: PsiType): Boolean = when (type) {
    is PsiPrimitiveType -> true
    is PsiArrayType -> isResolvableMapperType(type.componentType)
    is PsiWildcardType -> type.bound?.let(::isResolvableMapperType) ?: true
    is PsiClassType -> type.resolve() != null && type.parameters.all(::isResolvableMapperType)
    else -> false
}
