package com.algorist.zMyBatis.source

import com.algorist.zMyBatis.core.input.JavaParameterTypeContract
import com.algorist.zMyBatis.core.source.JavaDtoProperties
import com.algorist.zMyBatis.core.source.JavaTypeIdentity
import com.intellij.psi.CommonClassNames
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.ClassUtil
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

private val MARKER_INTERFACES = setOf("java.io.Serializable", "java.lang.Cloneable")

// Inherited and generic properties require additional source authority and type substitutions.
// Marker interfaces declare no getters, so they cannot alter captured DTO property types.
internal fun PsiClass.isDirectSourceDto(): Boolean =
    JavaAnnotationSourceCaptureAdapter.isEditableJavaSource(this) && !isInterface && !isRecord && !isEnum &&
        !hasTypeParameters() && hasOnlyObjectSuperclass() &&
        implementsListTypes.all { it.resolve()?.qualifiedName in MARKER_INTERFACES }

private fun PsiClass.hasOnlyObjectSuperclass(): Boolean =
    extendsListTypes.all { it.resolve()?.qualifiedName == CommonClassNames.JAVA_LANG_OBJECT }

// org.apache.ibatis.reflection.Reflector.isValidPropertyName
private fun isMapperProperty(name: String): Boolean =
    !name.startsWith('$') && name != "serialVersionUID" && name != "class"

internal fun declaredDtoProperties(type: PsiClass): JavaDtoProperties {
    val types = linkedMapOf<String, JavaTypeIdentity>()
    for (field in type.fields) {
        if (field.hasModifierProperty(PsiModifier.STATIC) || !isMapperProperty(field.name)) continue
        types[field.name] = field.type.mapperParameterTypeIdentity() ?: continue
    }
    // Stock MyBatis includes static getters. Never infer a field type or a
    // primitive default when its getter needs application code or is ambiguous.
    val getters = mutableMapOf<String, MutableList<PsiMethod>>()
    for (method in type.methods) {
        if (method.isConstructor || !method.parameterList.isEmpty) continue
        val property = mapperGetterProperty(method.name)?.takeIf(::isMapperProperty) ?: continue
        getters.getOrPut(property) { mutableListOf() }.add(method)
    }
    for ((property, candidates) in getters) {
        val identity = dtoGetter(candidates)?.returnType?.mapperParameterTypeIdentity()
        if (identity == null) types.remove(property) else types[property] = identity
    }
    return JavaDtoProperties(types, provenDefaultFields(type, types, getters.keys), ClassUtil.getJVMClassName(type))
}

private fun dtoGetter(candidates: List<PsiMethod>): PsiMethod? {
    if (candidates.any { it.hasModifierProperty(PsiModifier.STATIC) }) return null
    candidates.singleOrNull()?.let { return it }
    // MyBatis prefers isX to getX for primitive boolean only.
    if (candidates.size != 2 || candidates.any { it.returnType != com.intellij.psi.PsiTypes.booleanType() }) return null
    val preferred = candidates.singleOrNull { it.name.startsWith("is") } ?: return null
    return preferred.takeIf { candidates.any { method -> method.name == "get" + preferred.name.drop(2) } }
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
// default (0/false/null) through application initialization code or a computed property.
private fun provenDefaultFields(
    type: PsiClass,
    types: Map<String, JavaTypeIdentity>,
    getters: Set<String>,
): Set<String> {
    if (!type.hasOnlyObjectSuperclass() ||
        type.superClass?.qualifiedName !in setOf(null, CommonClassNames.JAVA_LANG_OBJECT)
    ) {
        return emptySet()
    }
    if (type.constructors.isNotEmpty() || type.initializers.any { !it.hasModifierProperty(PsiModifier.STATIC) }) {
        return emptySet()
    }
    val fields = type.fields.filterNot { it.hasModifierProperty(PsiModifier.STATIC) }
    if (fields.any { it.hasInitializer() }) return emptySet()
    return fields.filter { isMapperProperty(it.name) && it.name in types && it.name !in getters }
        .mapTo(mutableSetOf()) { it.name }
}
