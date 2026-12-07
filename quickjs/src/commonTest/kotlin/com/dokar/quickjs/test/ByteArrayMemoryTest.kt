package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Byte arrays handed from Kotlin to JavaScript are held in the runtime's own memory.
 *
 * They used to be copied into a buffer from plain malloc, which the memory limit does not count:
 * a script could hold any amount of them.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class ByteArrayMemoryTest {
    @Test
    fun byteArraysFromKotlinCountAgainstTheMemoryLimit() = runTest {
        quickJs {
            memoryLimit = 8L * 1024 * 1024
            val piece = UByteArray(512 * 1024) { 7u }
            function("piece") { piece }
            // 64 pieces are 32 MB, four times the limit.
            assertFailsWith<QuickJsException> {
                evaluate<Any?>(
                    """
                    (function () {
                        const held = [];
                        for (let i = 0; i < 64; i++) held.push(piece());
                        return held.length;
                    })()
                    """.trimIndent()
                )
            }
            assertEquals(2, evaluate<Int>("1 + 1"))
        }
    }

    @Test
    fun byteArraysOfEverySizeArriveIntact() = runTest {
        quickJs {
            for (size in listOf(0, 1, 8, 4096, 65_537)) {
                val signed = ByteArray(size) { (it * 31).toByte() }
                val unsigned = UByteArray(size) { (it * 17).toUByte() }
                function("signed") { signed }
                function("unsigned") { unsigned }
                // Summed in script, so that the bytes are read there and not only handed back.
                assertEquals(
                    signed.sumOf { it.toLong() },
                    evaluate<Long>("(function () { let s = 0; for (const b of signed()) s += b; return s; })()"),
                )
                assertEquals(
                    unsigned.sumOf { it.toLong() },
                    evaluate<Long>("(function () { let s = 0; for (const b of unsigned()) s += b; return s; })()"),
                )
                assertContentEquals(unsigned, evaluate<UByteArray>("unsigned()"))
            }
        }
    }
}
