package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Byte arrays handed from Kotlin to JavaScript are held in the runtime's own memory. */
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
}
