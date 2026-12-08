package com.dokar.quickjs.converter

import com.dokar.quickjs.qjsError
import kotlin.math.abs
import kotlin.math.floor
import kotlin.reflect.KType

@PublishedApi
internal expect fun <T : Any?> castValueOr(
    value: Any?,
    expectedType: KType,
    fallback: (value: Any) -> T
): T

internal fun safeCastToByteOrThrow(value: Long): Byte {
    if (value < Byte.MIN_VALUE || value > Byte.MAX_VALUE) {
        qjsError("Cannot cast Long($value) to Byte: value out of range.")
    }
    return value.toByte()
}

internal fun safeCastToShortOrThrow(value: Long): Short {
    if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
        qjsError("Cannot cast Long($value) to Short: value out of range.")
    }
    return value.toShort()
}

internal fun safeCastToIntOrThrow(value: Long): Int {
    if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
        qjsError("Cannot cast Long($value) to Int: value out of range.")
    }
    return value.toInt()
}

internal fun safeCastToFloatOrThrow(value: Double): Float {
    // Float.MIN_VALUE is the smallest positive Float: zero and negative numbers are in range
    val magnitude = abs(value)
    if (magnitude > Float.MAX_VALUE || value != 0.0 && magnitude < Float.MIN_VALUE) {
        qjsError("Cannot cast Double($value) to Float: value out of range.")
    }
    return value.toFloat()
}

/** The engine holds a whole number outside the 32-bit range as a Double. */
internal fun safeCastToLongOrThrow(value: Double): Long {
    if (value != floor(value)) {
        qjsError("Cannot cast Double($value) to Long: not a whole number.")
    }
    // Long.MAX_VALUE.toDouble() is 2 ** 63, the first number that is too large for a Long
    if (value < Long.MIN_VALUE.toDouble() || value >= Long.MAX_VALUE.toDouble()) {
        qjsError("Cannot cast Double($value) to Long: value out of range.")
    }
    return value.toLong()
}