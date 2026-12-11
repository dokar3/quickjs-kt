package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.converter.castValueOr
import kotlin.reflect.KType
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ValueCastingTest {
    @Test
    fun longToFloat() {
        assertEquals(1f, castValueOrThrow(1L, typeOf<Float>()))
    }

    @Test
    fun longToDouble() {
        assertEquals(1.0, castValueOrThrow(1L, typeOf<Double>()))
    }

    @Test
    fun longToInt() {
        assertEquals(1, castValueOrThrow(1L, typeOf<Int>()))
    }

    @Test
    fun longToIntOutOfRange() {
        val belowMin = Int.MIN_VALUE.toLong() - 1
        assertEquals(
            "Cannot cast Long($belowMin) to Int: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(belowMin, typeOf<Int>()) }.message,
        )
        val aboveMax = Int.MAX_VALUE.toLong() + 1
        assertEquals(
            "Cannot cast Long($aboveMax) to Int: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(aboveMax, typeOf<Int>()) }.message,
        )
    }

    @Test
    fun longToShort() {
        assertEquals(1.toShort(), castValueOrThrow(1L, typeOf<Short>()))
    }

    @Test
    fun longToShortOutOfRange() {
        val belowMin = Short.MIN_VALUE.toLong() - 1
        assertEquals(
            "Cannot cast Long($belowMin) to Short: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(belowMin, typeOf<Short>()) }.message,
        )
        val aboveMax = Short.MAX_VALUE.toLong() + 1
        assertEquals(
            "Cannot cast Long($aboveMax) to Short: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(aboveMax, typeOf<Short>()) }.message,
        )
    }

    @Test
    fun longToByte() {
        assertEquals(1.toByte(), castValueOrThrow(1L, typeOf<Byte>()))
    }

    @Test
    fun longToByteOutOfRange() {
        val belowMin = Byte.MIN_VALUE.toLong() - 1
        assertEquals(
            "Cannot cast Long($belowMin) to Byte: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(belowMin, typeOf<Byte>()) }.message,
        )
        val aboveMax = Byte.MAX_VALUE.toLong() + 1
        assertEquals(
            "Cannot cast Long($aboveMax) to Byte: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(aboveMax, typeOf<Byte>()) }.message,
        )
    }

    @Test
    fun doubleToFloat() {
        assertEquals(1f, castValueOrThrow(1.0, typeOf<Float>()))
    }

    @Test
    fun doubleToFloatOutOfRange() {
        assertEquals(
            "Cannot cast Double(${Double.MIN_VALUE}) to Float: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(Double.MIN_VALUE, typeOf<Float>()) }.message,
        )
        // Note: Float.MAX_VALUE.toDouble() + 1 > Float.MAX_VALUE won't work
        assertEquals(
            "Cannot cast Double(${Double.MAX_VALUE}) to Float: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(Double.MAX_VALUE, typeOf<Float>()) }.message,
        )
    }

    @Test
    fun doubleToFloatAtAndBelowZero() {
        assertEquals(0f, castValueOrThrow(0.0, typeOf<Float>()))
        assertEquals(-1.5f, castValueOrThrow(-1.5, typeOf<Float>()))
        assertEquals(-Float.MAX_VALUE, castValueOrThrow(-Float.MAX_VALUE.toDouble(), typeOf<Float>()))
        assertEquals(
            "Cannot cast Double(${-Double.MAX_VALUE}) to Float: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(-Double.MAX_VALUE, typeOf<Float>()) }.message,
        )
        assertEquals(
            "Cannot cast Double(${-Double.MIN_VALUE}) to Float: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(-Double.MIN_VALUE, typeOf<Float>()) }.message,
        )
    }

    @Test
    fun doubleToLong() {
        // What the engine hands over for 2 ** 31, 2 ** 53 and -(2 ** 40)
        assertEquals(2147483648L, castValueOrThrow(2147483648.0, typeOf<Long>()))
        assertEquals(9007199254740992L, castValueOrThrow(9007199254740992.0, typeOf<Long>()))
        assertEquals(-1099511627776L, castValueOrThrow(-1099511627776.0, typeOf<Long>()))
        assertEquals(
            "Cannot cast Double(1.5) to Long: not a whole number.",
            assertFailsWith<QuickJsException> { castValueOrThrow(1.5, typeOf<Long>()) }.message,
        )
        assertEquals(
            "Cannot cast Double(${Double.NaN}) to Long: not a whole number.",
            assertFailsWith<QuickJsException> { castValueOrThrow(Double.NaN, typeOf<Long>()) }.message,
        )
        assertEquals(
            "Cannot cast Double(${1e19}) to Long: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(1e19, typeOf<Long>()) }.message,
        )
        assertEquals(
            "Cannot cast Double(${Double.POSITIVE_INFINITY}) to Long: value out of range.",
            assertFailsWith<QuickJsException> { castValueOrThrow(Double.POSITIVE_INFINITY, typeOf<Long>()) }.message,
        )
    }

    @Test
    fun unsupportedCasting() {
        assertFailsWith<IllegalStateException> { castValueOrThrow("", typeOf<Float>()) }
        assertFailsWith<IllegalStateException> { castValueOrThrow(1, typeOf<Float>()) }
        assertFailsWith<IllegalStateException> { castValueOrThrow(1, typeOf<Long>()) }
    }
}

private fun <T : Any?> castValueOrThrow(
    value: Any?,
    expectedType: KType,
): T {
    return castValueOr<T>(
        value,
        expectedType
    ) {
        error("Failed to convert ${it::class} to $expectedType")
    }
}