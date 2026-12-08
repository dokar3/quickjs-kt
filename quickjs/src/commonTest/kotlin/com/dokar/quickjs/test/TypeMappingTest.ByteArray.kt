package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class UInt8ArrayMapping {
    @Test
    fun byteArrays() = runTest {
        val array = byteArrayOf(0, 1, 10, 127)
        quickJs {
            function("getBuffer") { array }

            assertContentEquals(array, evaluate<ByteArray>("getBuffer()"))
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    @Test
    fun uByteArrays() = runTest {
        val array = ubyteArrayOf(0u, 10u, 100u, 255u)
        quickJs {
            function("getBuffer") { array }

            assertContentEquals(array, evaluate<UByteArray>("getBuffer()"))
        }
    }

    @Test
    fun emptyByteArrays() = runTest {
        val array = byteArrayOf()
        quickJs {
            function("getBuffer") { array }

            assertContentEquals(array, evaluate<ByteArray>("getBuffer()"))
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    @Test
    fun emptyUByteArrays() = runTest {
        val array = ubyteArrayOf()
        quickJs {
            function("getBuffer") { array }

            assertContentEquals(array, evaluate<UByteArray>("getBuffer()"))
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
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