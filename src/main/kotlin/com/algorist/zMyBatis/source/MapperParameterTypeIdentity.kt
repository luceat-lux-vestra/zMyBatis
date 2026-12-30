package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.input.JavaParameterTypeContract
import com.algorist.zMyBatis.core.source.JavaDtoProperties
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.intellij.psi.CommonClassNames
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiModifier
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

// Inherited and generic properties require additional source authority and type substitutions.
internal fun PsiClass.isDirectSourceDto(): Boolean =
    JavaAnnotationSourceCaptureAdapter.isEditableJavaSource(this) && !isInterface && !isRecord && !isEnum &&
        !hasTypeParameters() && extendsListTypes.isEmpty() && implementsListTypes.isEmpty()

internal fun declaredDtoProperties(type: PsiClass): JavaDtoProperties {
    val types = linkedMapOf<String, JavaTypeIdentity>()
    for (field in type.fields) {
        if (field.hasModifierProperty(PsiModifier.STATIC)) continue
        types[field.name] = field.type.mapperParameterTypeIdentity() ?: continue
    }
    // MyBatis prefers a getter to its backing field. Never fall back to a field
    // when there are competing getters or an unresolved return type.
    val getters = mutableSetOf<String>()
    for (method in type.methods) {
        if (method.hasModifierProperty(PsiModifier.STATIC) || method.parameterList.parametersCount != 0) continue
        val property = mapperGetterProperty(method.name) ?: continue
        val identity = method.returnType?.mapperParameterTypeIdentity()
        if (getters.add(property) && identity != null) types[property] = identity else types.remove(property)
    }
    return JavaDtoProperties(types, defaultPrimitiveFields(type, getters))
}

internal fun mapperGetterProperty(name: String): String? {
    val suffix = when {
        name.startsWith("get") -> name.drop(3)
        name.startsWith("is") -> name.drop(2)
        else -> return null
    }
    return suffix.takeIf { it.isNotEmpty() }?.let(java.beans.Introspector::decapitalize)
}

// Another field initializer can also write the omitted field. Never infer a JVM
// default through application initialization code or a computed property.
private fun defaultPrimitiveFields(type: PsiClass, getters: Set<String>): Set<String> {
    if (type.constructors.isNotEmpty() || type.initializers.any { !it.hasModifierProperty(PsiModifier.STATIC) }) {
        return emptySet()
    }
    val fields = type.fields.filterNot { it.hasModifierProperty(PsiModifier.STATIC) }
    if (fields.any { it.hasInitializer() }) return emptySet()
    return fields.filter { it.type is PsiPrimitiveType && it.name !in getters }.mapTo(mutableSetOf()) { it.name }
}
