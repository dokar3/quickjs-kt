package com.dokar.quickjs.converter

import com.dokar.quickjs.qjsError
import kotlin.reflect.KClass
import kotlin.reflect.KType

@PublishedApi
internal class TypeConverters {
    private val converters = mutableListOf<TypeConverter<*, *>>()
    private val classTypeMap = mutableMapOf<KClass<*>, KType>()

    fun addConverters(vararg serializers: TypeConverter<*, *>) {
        this.converters.addAll(serializers)
        for (converter in converters) {
            classTypeMap[converter.sourceType.classifier as KClass<*>] = converter.sourceType
            classTypeMap[converter.targetType.classifier as KClass<*>] = converter.targetType
        }
    }

    fun typeOfClass(cls: KClass<*>): KType? {
        return classTypeMap[cls]
    }

    fun <T> castOrConvert(value: Any?, targetType: KType): T {
        return castValueOr(value, targetType) {
            convert(it, typeOfInstance(this, it), targetType)
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun <S : Any?, T : Any?> convert(source: S, sourceType: KType, targetType: KType): T {
        if (sourceType == targetType) {
            return source as T
        }
        val converter = findConverter<S, T>(sourceType, targetType)
        if (converter != null) {
            return converter.convertToTarget(source)
        }
        findConverter<T, S>(targetType, sourceType)?.convertToSource(source)?.let { return it }
        qjsError("No such type converter to convert '$sourceType' to '$targetType'")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <S, T> findConverter(source: KType, target: KType): TypeConverter<S, T>? {
        return converters.find {
            it.sourceType.equalsWithoutNullable(source) && it.targetType.equalsWithoutNullable(target)
        } as TypeConverter<S, T>?
    }

    private fun KType.equalsWithoutNullable(other: KType): Boolean {
        return this.classifier == other.classifier && this.arguments == other.arguments
    }
}
