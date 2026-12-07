package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

/**
 * A script that reaches the memory limit must get an error, and the runtime must go on working.
 *
 * With an engine older than its commit cd97c2b the async test ends the process: the engine uses
 * the error object after it has freed it while it builds the error's stack trace (bellard/quickjs
 * issues 529 and 533).
 */
class OutOfMemoryTest {
    /** Each allocates until the memory limit stops it, in a different kind of value. */
    private val allocations = listOf(
        "const a = []; for (;;) a.push(new Array(1024).fill(a.length));",
        "let s = 'routine'; for (;;) s += s;",
        "const m = new Map(); for (let i = 0; ; i++) m.set(i, { index: i, text: 'value' + i });",
        "const a = []; for (;;) a.push(new ArrayBuffer(512 * 1024));",
        "const f = []; for (let i = 0; ; i++) { const big = new Array(256).fill(i); f.push(() => big); }",
        "const a = []; for (;;) a.push(new Error('e'.repeat(2000)));",
    )

    @Test
    fun outOfMemoryInPlainFunction() = runTest(timeout = 5.minutes) {
        quickJs {
            memoryLimit = MEMORY_LIMIT
            for (allocation in allocations) {
                repeat(ROUNDS) {
                    assertFailsWith<QuickJsException> {
                        evaluate<Any?>("(function () { $allocation })()")
                    }
                    assertEquals(2, evaluate<Int>("1 + 1"))
                }
            }
        }
    }

    @Test
    fun outOfMemoryInAsyncFunction() = runTest(timeout = 5.minutes) {
        quickJs {
            memoryLimit = MEMORY_LIMIT
            for (allocation in allocations) {
                repeat(ROUNDS) {
                    assertFailsWith<QuickJsException> {
                        evaluate<Any?>("await (async () => { await null; $allocation })()")
                    }
                    assertEquals(2, evaluate<Int>("1 + 1"))
                }
            }
        }
    }

    private companion object {
        const val MEMORY_LIMIT = 8L * 1024 * 1024
        const val ROUNDS = 10
    }
}
