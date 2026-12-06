package com.dokar.quickjs.converter

import com.dokar.quickjs.binding.JsObject
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

private val UNIT_TYPE: KType = typeOf<Unit>()
private val BYTE_TYPE: KType = typeOf<Byte>()
private val SHORT_TYPE: KType = typeOf<Short>()
private val INT_TYPE: KType = typeOf<Int>()
private val LONG_TYPE: KType = typeOf<Long>()
private val FLOAT_TYPE: KType = typeOf<Float>()
private val DOUBLE_TYPE: KType = typeOf<Double>()
private val BOOLEAN_TYPE: KType = typeOf<Boolean>()
private val STRING_TYPE: KType = typeOf<String>()
private val BYTE_ARRAY_TYPE: KType = typeOf<ByteArray>()
@OptIn(ExperimentalUnsignedTypes::class)
private val UBYTE_ARRAY_TYPE: KType = typeOf<UByteArray>()
private val ARRAY_TYPE: KType = typeOf<Array<*>>()
private val LIST_TYPE: KType = typeOf<List<*>>()
private val SET_TYPE: KType = typeOf<Set<*>>()
@PublishedApi
internal val JS_OBJECT_TYPE: KType = typeOf<JsObject>()
private val MAP_TYPE: KType = typeOf<Map<*, *>>()
private val ERROR_TYPE: KType = typeOf<Error>()

@OptIn(ExperimentalContracts::class, ExperimentalUnsignedTypes::class)
@PublishedApi
internal fun canConvertReturnInternally(instance: Any?): Boolean {
    contract {
        returns(false) implies (instance != null)
    }
    return when (instance) {
        null,
        Unit,
        is String,
        is Int,
        is Long,
        is Double,
        is Boolean,
        is Byte,
        is Short,
        is Float,
        is ByteArray,
        is UByteArray,
        is Array<*>,
        is List<*>,
        is Set<*>,
        is JsObject,
        is Map<*, *>,
        is Error -> true
        else -> false
    }
}

@OptIn(ExperimentalUnsignedTypes::class)
@PublishedApi
internal fun typeOfClass(typeConverters: TypeConverters, cls: KClass<*>): KType {
    return when (cls) {
        Unit::class -> UNIT_TYPE
        Byte::class -> BYTE_TYPE
        Short::class -> SHORT_TYPE
        Int::class -> INT_TYPE
        Long::class -> LONG_TYPE
        Float::class -> FLOAT_TYPE
        Double::class -> DOUBLE_TYPE
        Boolean::class -> BOOLEAN_TYPE
        String::class -> STRING_TYPE
        ByteArray::class -> BYTE_ARRAY_TYPE
        UByteArray::class -> UBYTE_ARRAY_TYPE
        Array::class -> ARRAY_TYPE
        List::class -> LIST_TYPE
        Set::class -> SET_TYPE
        JsObject::class -> JS_OBJECT_TYPE
        Map::class -> MAP_TYPE
        Error::class -> ERROR_TYPE
        else -> typeConverters.typeOfClass(cls)
            ?: throw IllegalStateException(
                "Cannot find the kotlin type of class '$cls', " +
                        "did you forget to add a type converter for it?"
            )
    }
}

@PublishedApi
internal fun typeOfInstance(typeConverters: TypeConverters, instance: Any): KType {
    return typeOfInstance(instance)
        ?: typeConverters.typeOfClass(instance::class)
        ?: throw IllegalStateException(
            "Cannot find the kotlin type of object $instance (${instance::class}), " +
                    "did you forget to add a type converter for it?"
        )
}

@OptIn(ExperimentalUnsignedTypes::class)
private fun typeOfInstance(instance: Any): KType? {
    return when (instance) {
        Unit -> UNIT_TYPE
        is Byte -> BYTE_TYPE
        is Short -> SHORT_TYPE
        is Int -> INT_TYPE
        is Long -> LONG_TYPE
        is Float -> FLOAT_TYPE
        is Double -> DOUBLE_TYPE
        is Boolean -> BOOLEAN_TYPE
        is String -> STRING_TYPE
        is ByteArray -> BYTE_ARRAY_TYPE
        is UByteArray -> UBYTE_ARRAY_TYPE
        is Array<*> -> ARRAY_TYPE
        is List<*> -> LIST_TYPE
        is Set<*> -> SET_TYPE
        is JsObject -> JS_OBJECT_TYPE
        is Map<*, *> -> MAP_TYPE
        is Error -> ERROR_TYPE
        else -> null
    }
}
