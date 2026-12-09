package com.dokar.quickjs.bridge

// The engine reads and writes a lone surrogate as the three bytes of its code. Kotlin's UTF-8
// conversions refuse that, so only a text they refuse is converted here.

internal fun encodeForEngine(text: String): ByteArray =
    try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        encodeUnits(text)
    }

internal fun decodeFromEngine(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        decodeUnits(bytes)
    }

/** Every UTF-16 unit as a sequence of its own, which the engine takes for a pair as well. */
private fun encodeUnits(text: String): ByteArray {
    val bytes = ByteArray(text.length * 3)
    var size = 0
    for (char in text) {
        val unit = char.code
        when {
            unit < 0x80 -> bytes[size++] = unit.toByte()

            unit < 0x800 -> {
                bytes[size++] = (0xC0 or (unit shr 6)).toByte()
                bytes[size++] = (0x80 or (unit and 0x3F)).toByte()
            }

            else -> {
                bytes[size++] = (0xE0 or (unit shr 12)).toByte()
                bytes[size++] = (0x80 or ((unit shr 6) and 0x3F)).toByte()
                bytes[size++] = (0x80 or (unit and 0x3F)).toByte()
            }
        }
    }
    return bytes.copyOf(size)
}

/** Reads what the engine wrote: well-formed but for the surrogates that stand alone. */
private fun decodeUnits(bytes: ByteArray): String {
    val units = CharArray(bytes.size)
    var size = 0
    var index = 0
    fun next() = bytes[index++].toInt() and 0x3F
    while (index < bytes.size) {
        val first = bytes[index++].toInt() and 0xFF
        when {
            first < 0x80 -> units[size++] = first.toChar()

            first < 0xE0 -> units[size++] = (((first and 0x1F) shl 6) or next()).toChar()

            first < 0xF0 ->
                units[size++] = (((first and 0x0F) shl 12) or (next() shl 6) or next()).toChar()

            else -> {
                val code = (((first and 0x07) shl 18) or (next() shl 12) or (next() shl 6) or next()) - 0x10000
                units[size++] = (0xD800 + (code shr 10)).toChar()
                units[size++] = (0xDC00 + (code and 0x3FF)).toChar()
            }
        }
    }
    return units.concatToString(0, size)
}
