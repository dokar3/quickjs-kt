package com.dokar.quickjs.test

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** A typed array that shows a part of a buffer arrives in Kotlin as that part only. */
@OptIn(ExperimentalUnsignedTypes::class)
class TypedArrayViewTest {
    @Test
    fun arrayThatShowsAPartOfABufferArrivesAsThatPart() = runTest {
        quickJs {
            assertContentEquals(
                byteArrayOf(3, 4),
                evaluate<ByteArray>("new Int8Array([1, 2, 3, 4]).subarray(2)"),
            )
            assertContentEquals(
                ubyteArrayOf(2u, 3u),
                evaluate<UByteArray>("new Uint8Array([1, 2, 3, 4]).subarray(1, 3)"),
            )
            assertContentEquals(
                ubyteArrayOf(7u, 6u),
                evaluate<UByteArray>("new Uint8Array(new Uint8Array([9, 8, 7, 6, 5]).buffer, 2, 2)"),
            )
            assertContentEquals(
                ubyteArrayOf(),
                evaluate<UByteArray>("new Uint8Array([1, 2]).subarray(2)"),
            )
            // The whole of a buffer
            assertContentEquals(
                ubyteArrayOf(1u, 2u, 255u),
                evaluate<UByteArray>("new Uint8Array([1, 2, 255])"),
            )
        }
    }

    @Test
    fun arrayThatShowsAPartOfABufferArrivesAsThatPartInAHostFunction() = runTest {
        quickJs {
            val received = mutableListOf<Any?>()
            function("take") { args ->
                received += args[0]
                null
            }

            evaluate<Any?>("take(new Int8Array([1, 2, 3, 4]).subarray(1, 3))")
            evaluate<Any?>("take(new Uint8Array(new Uint8Array([9, 8, 7, 6, 5]).buffer, 2, 2))")

            assertContentEquals(byteArrayOf(2, 3), received[0] as ByteArray)
            assertContentEquals(ubyteArrayOf(7u, 6u), received[1] as UByteArray)
        }
    }
}
