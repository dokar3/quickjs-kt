package com.dokar.quickjs.test

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class ConcurrentLifecycleTest {
    @Test
    fun concurrentCreate() = runBlocking {
        withTimeout(60_000) {
            quickJs(Dispatchers.IO) {
                function("noop") {}
                repeat(200) {
                    val instances = arrayOfNulls<QuickJs>(8)
                    try {
                        coroutineScope {
                            val start = CompletableDeferred<Unit>()
                            val jobs = List(8) { i ->
                                launch(Dispatchers.Default) {
                                    start.await()
                                    instances[i] = QuickJs.create(Dispatchers.IO)
                                }
                            }
                            start.complete(Unit)
                            jobs.joinAll()
                        }
                    } finally {
                        instances.forEach { it?.close() }
                    }
                }
                assertEquals(null, evaluate<Any?>("noop()"))
            }
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    @Test
    fun concurrentCreateAndClose() = runBlocking {
        withTimeout(60_000) {
            val start = CompletableDeferred<Unit>()
            val jobs = List(8) {
                launch(Dispatchers.Default) {
                    start.await()
                    repeat(500) { i ->
                        quickJs(Dispatchers.IO) {
                            if (i % 25 == 0) {
                                function("noop") {}
                                function("bytes") { ubyteArrayOf(1u, 2u) }
                                assertEquals(null, evaluate<Any?>("noop()"))
                                assertEquals(2, evaluate<UByteArray>("bytes()").size)
                                memoryUsage
                            }
                        }
                    }
                }
            }
            start.complete(Unit)
            jobs.joinAll()
        }
    }

    @OptIn(ExperimentalUnsignedTypes::class)
    @Test
    fun createAndCloseWhileEvaluating() = runBlocking {
        withTimeout(60_000) {
            val start = CompletableDeferred<Unit>()
            val churner = launch(Dispatchers.Default) {
                start.await()
                while (isActive) {
                    QuickJs.create(Dispatchers.IO).close()
                }
            }

            try {
                quickJs(Dispatchers.IO) {
                    function("noop") {}
                    function("bytes") { ubyteArrayOf(1u, 2u, 3u) }
                    start.complete(Unit)
                    repeat(2_000) {
                        assertEquals(null, evaluate<Any?>("noop()"))
                        assertEquals(3, evaluate<UByteArray>("bytes()").size)
                    }
                }
            } finally {
                churner.cancelAndJoin()
            }
        }
    }
}
