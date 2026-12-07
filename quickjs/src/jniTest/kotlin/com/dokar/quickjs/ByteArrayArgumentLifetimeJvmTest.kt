package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.test.runTest
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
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
                // The arrays of the earlier calls: by now only this list knows of them. In the
                // last call they are looked for. A collection is only asked for and may come
                // later, so it is asked for until enough of them are gone, for a while
                if (earlier.size == CALLS - 1) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
                    while (true) {
                        System.gc()
                        freeDuringTheEvaluation = earlier.count { it.get() == null }
                        if (freeDuringTheEvaluation >= CALLS / 2 || System.nanoTime() > deadline) break
                        Thread.sleep(20)
                    }
                }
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

        /** How long the arrays are given to be collected. */
        const val WAIT_SECONDS = 20L
    }
}
