package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.test.runTest
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A byte array that a script passes to a function binding must be free again when the binding has
 * returned and nobody kept it.
 *
 * The JNI bridge used to keep a reference of its own to the bytes of every Uint8Array it passed,
 * until the evaluation returned. A script that passed arrays in a loop filled the Java heap with
 * arrays nobody could use.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class ByteArrayArgumentLifetimeJvmTest {
    @Test
    fun bytesOfAUint8ArrayArgumentAreFreeBeforeTheEvaluationReturns() = runTest {
        quickJs {
            val earlier = ArrayList<WeakReference<ByteArray>>()
            var freeDuringTheEvaluation = 0
            function("take") { args ->
                // The arrays of the earlier calls: by now only this list knows of them
                System.gc()
                freeDuringTheEvaluation = earlier.count { it.get() == null }
                earlier += WeakReference((args[0] as UByteArray).asByteArray())
            }

            evaluate<Any?>(
                """
                const bytes = new Uint8Array($SIZE);
                for (let i = 0; i < $CALLS; i++) take(bytes);
                """.trimIndent()
            )

            assertTrue(
                freeDuringTheEvaluation >= CALLS / 2,
                "Of the ${CALLS - 1} arrays passed before the last call, $freeDuringTheEvaluation were free " +
                        "while the evaluation was still running",
            )
        }
    }

    private companion object {
        const val SIZE = 64 * 1024
        const val CALLS = 20
    }
}
