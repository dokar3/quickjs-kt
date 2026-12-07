package com.dokar.quickjs.bridge

/*
 * Text between Kotlin and the engine.
 *
 * Both sides hold a text as UTF-16 units, and both allow a surrogate that stands alone: a high one
 * with no low one after it, or a low one with no high one before it. The engine takes and gives
 * text as UTF-8, and writes such a surrogate as the three bytes of its own code. Kotlin's own
 * UTF-8 conversions do not: they put U+FFFD in its place, or refuse the text when they are told
 * to. Here they are told to. A text they refuse is a text with such a surrogate, and only that
 * text is converted by the code of this file; every other text takes Kotlin's conversion and
 * nothing else. (Looking through every text for such a surrogate first is the other way to do
 * it. It took as long as the conversion itself: 8,000 characters each way went from 85 to 156
 * microseconds on a desktop.)
 */

/** The bytes the engine takes for [text]. */
internal fun encodeForEngine(text: String): ByteArray =
    try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (loneSurrogate: CharacterCodingException) {
        encodeWithLoneSurrogates(text)
    }

/** The text of [bytes] that the engine gave. */
internal fun decodeFromEngine(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (loneSurrogate: CharacterCodingException) {
        decodeWithLoneSurrogates(bytes)
    }

private fun encodeWithLoneSurrogates(text: String): ByteArray {
    val length = text.length
    // At most three bytes for a unit; a pair takes four bytes for its two units
    val bytes = ByteArray(length * 3)
    var size = 0
    var index = 0
    while (index < length) {
        val unit = text[index].code
        when {
            unit < 0x80 -> bytes[size++] = unit.toByte()

            unit < 0x800 -> {
                bytes[size++] = (0xC0 or (unit shr 6)).toByte()
                bytes[size++] = (0x80 or (unit and 0x3F)).toByte()
            }

            text[index].isHighSurrogate() && index + 1 < length && text[index + 1].isLowSurrogate() -> {
                val code = 0x10000 + ((unit - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
                bytes[size++] = (0xF0 or (code shr 18)).toByte()
                bytes[size++] = (0x80 or ((code shr 12) and 0x3F)).toByte()
                bytes[size++] = (0x80 or ((code shr 6) and 0x3F)).toByte()
                bytes[size++] = (0x80 or (code and 0x3F)).toByte()
                index++
            }

            // Every other unit, a surrogate that stands alone among them
            else -> {
                bytes[size++] = (0xE0 or (unit shr 12)).toByte()
                bytes[size++] = (0x80 or ((unit shr 6) and 0x3F)).toByte()
                bytes[size++] = (0x80 or (unit and 0x3F)).toByte()
            }
        }
        index++
    }
    return bytes.copyOf(size)
}

private fun decodeWithLoneSurrogates(bytes: ByteArray): String {
    // A unit for every byte is more than enough
    val units = CharArray(bytes.size)
    var size = 0
    var index = 0
    while (index < bytes.size) {
        val first = bytes[index].toInt() and 0xFF
        val left = bytes.size - index
        when {
            first < 0x80 -> {
                units[size++] = first.toChar()
                index += 1
            }

            first in 0xC0..0xDF && left >= 2 -> {
                units[size++] = (((first and 0x1F) shl 6) or continuation(bytes, index + 1)).toChar()
                index += 2
            }

            first in 0xE0..0xEF && left >= 3 -> {
                val code = ((first and 0x0F) shl 12) or
                        (continuation(bytes, index + 1) shl 6) or
                        continuation(bytes, index + 2)
                // A surrogate that stands alone is a unit like any other
                units[size++] = code.toChar()
                index += 3
            }

            first in 0xF0..0xF7 && left >= 4 -> {
                val code = (((first and 0x07) shl 18) or
                        (continuation(bytes, index + 1) shl 12) or
                        (continuation(bytes, index + 2) shl 6) or
                        continuation(bytes, index + 3)) - 0x10000
                units[size++] = (0xD800 + (code shr 10)).toChar()
                units[size++] = (0xDC00 + (code and 0x3FF)).toChar()
                index += 4
            }

            // Not what the engine writes
            else -> {
                units[size++] = '�'
                index += 1
            }
        }
    }
    return units.concatToString(0, size)
}

private fun continuation(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0x3F
