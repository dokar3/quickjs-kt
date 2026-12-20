package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ThreadStackLimitTest {
    @Test
    fun recursionFailsOnAThreadWithLessStackThanTheLimit() {
        // The default limit (1 MB) is the whole stack of this thread
        val thread = Executors.newSingleThreadExecutor { Thread(null, it, "1mb-stack", 1024 * 1024L) }
        thread.asCoroutineDispatcher().use { dispatcher ->
            val error = runBlocking(dispatcher) {
                quickJs(jobDispatcher = dispatcher) {
                    assertFailsWith<QuickJsException> { evaluate<Any?>("function r() { return r() } r()") }
                }
            }
            assertEquals("InternalError: stack overflow", error.message?.substringBefore('\n'))
        }
    }
}
