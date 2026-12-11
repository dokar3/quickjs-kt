package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class UInt8ArrayMapping {
    @OptIn(ExperimentalUnsignedTypes::class)
    @Test
    fun byteArraysOfEverySizeArriveIntact() = runTest {
        quickJs {
            for (size in listOf(0, 1, 8, 4096, 65_537)) {
                val signed = ByteArray(size) { (it * 31).toByte() }
                val unsigned = UByteArray(size) { (it * 17).toUByte() }
                function("signed") { signed }
                function("unsigned") { unsigned }
                assertEquals(
                    signed.sumOf { it.toLong() },
                    evaluate<Long>("(function () { let s = 0; for (const b of signed()) s += b; return s; })()"),
                )
                assertEquals(
                    unsigned.sumOf { it.toLong() },
                    evaluate<Long>("(function () { let s = 0; for (const b of unsigned()) s += b; return s; })()"),
                )
                assertContentEquals(signed, evaluate<ByteArray>("signed()"))
                assertContentEquals(unsigned, evaluate<UByteArray>("unsigned()"))
            }
        }
    }
}