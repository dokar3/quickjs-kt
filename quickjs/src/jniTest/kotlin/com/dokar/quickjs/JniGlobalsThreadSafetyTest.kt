package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every thread here owns its QuickJs instance, which is all the library asks for. The JNI bridge
 * however shares one process-wide cache (the JavaVM, class references, method and field ids)
 * between all instances, so creating or closing an instance on one thread must not take that
 * cache away from an instance that is in the middle of a host call on another thread.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class JniGlobalsThreadSafetyTest {
    /** One long-lived instance makes host calls while other threads create and close theirs. */
    @Test
    fun instanceInUseSurvivesInstancesCreatedAndClosedOnOtherThreads() {
        val threads = TestThreads()
        val instanceCreated = CountDownLatch(1)
        val evaluations = AtomicInteger()
        val lifecycles = AtomicInteger()

        threads.start("long-lived") {
            try {
                quickJs(Dispatchers.Default) {
                    val calls = HostCalls()
                    defineHostFunctions(calls)
                    instanceCreated.countDown()
                    while (threads.keepRunning) {
                        runBlocking { evaluateHostCalls(calls, iterations = 500) }
                        evaluations.incrementAndGet()
                    }
                }
            } finally {
                instanceCreated.countDown()
            }
        }
        if (!instanceCreated.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            // The thread is told to end, or it would go on after the test
            threads.stop()
            fail("The long-lived instance was not created.")
        }

        repeat(2) { index ->
            threads.start("create-close-$index") {
                while (threads.keepRunning) {
                    quickJs(Dispatchers.Default) {
                        assertEquals(3L, runBlocking { evaluate<Long>("1 + 2") })
                    }
                    lifecycles.incrementAndGet()
                }
            }
        }

        threads.runFor(RUN_MILLIS)

        assertTrue(evaluations.get() > 0, "The long-lived instance evaluated nothing.")
        assertTrue(lifecycles.get() > 0, "No instance was created and closed meanwhile.")
    }

    /**
     * No instance outlives one iteration of its thread's loop, so the number of live instances
     * keeps dropping to zero, which clears the cache, while another thread creates an instance.
     */
    @Test
    fun instancesWorkWhileTheLastOneKeepsBeingClosedOnOtherThreads() {
        val threads = TestThreads()
        val lifecycles = AtomicInteger()

        repeat(2) { index ->
            threads.start("create-call-close-$index") {
                while (threads.keepRunning) {
                    quickJs(Dispatchers.Default) {
                        val calls = HostCalls()
                        defineHostFunctions(calls)
                        runBlocking { evaluateHostCalls(calls, iterations = 20) }
                    }
                    lifecycles.incrementAndGet()
                }
            }
        }

        threads.runFor(RUN_MILLIS)

        assertTrue(lifecycles.get() > 0, "No instance was created, used and closed.")
    }

    /**
     * The cache is cleared when the last instance is closed. Here that moment is made to meet the
     * creation of the next instance: there is one instance, and one thread closes it while the
     * other creates one, both let go at the same time. The new instance must work.
     */
    @Test
    fun instanceCreatedWhileTheLastOneIsClosedWorks() {
        val failures = ConcurrentLinkedQueue<Throwable>()
        var last = QuickJs.create(Dispatchers.Default)
        try {
            repeat(TEARDOWN_ROUNDS) { round ->
                val go = CyclicBarrier(2)
                val closing = last
                val created = AtomicReference<QuickJs?>()
                val closer = thread(name = "close-last-$round", isDaemon = true) {
                    try {
                        go.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        closing.close()
                    } catch (failure: Throwable) {
                        failures += failure
                    }
                }
                val creator = thread(name = "create-next-$round", isDaemon = true) {
                    try {
                        go.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        val next = QuickJs.create(Dispatchers.Default)
                        created.set(next)
                        val calls = HostCalls()
                        next.defineHostFunctions(calls)
                        runBlocking { next.evaluateHostCalls(calls, iterations = 5) }
                    } catch (failure: Throwable) {
                        failures += failure
                    }
                }
                for (worker in listOf(closer, creator)) {
                    worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                    if (worker.isAlive) fail("Thread '${worker.name}' did not finish.")
                }
                // The new instance is this test's to close, also when the round has failed
                created.get()?.let { last = it }
                failures.poll()?.let { throw AssertionError("Round $round failed: $it", it) }
                if (last === closing) fail("No instance was created in round $round.")
            }
        } finally {
            if (failures.isEmpty()) last.close()
        }
    }

    /** What the host functions of one instance saw. Only touched by the thread evaluating. */
    private class HostCalls {
        var unitCalls = 0
        var unitArgumentSum = 0L
        var byteArrayCalls = 0
    }

    private fun QuickJs.defineHostFunctions(calls: HostCalls) {
        // Returns Unit, which the bridge recognizes with its cached kotlin.Unit class.
        function("noop") { args ->
            calls.unitCalls++
            calls.unitArgumentSum += args[0] as Long
        }
        // Receives and returns a UByteArray, which the bridge builds and reads with its cached
        // kotlin.UByteArray class, constructor and field.
        function("flip") { args ->
            val bytes = args[0] as UByteArray
            calls.byteArrayCalls++
            UByteArray(bytes.size) { bytes[it].inv() }
        }
    }

    /** Runs a script that makes 2 * [iterations] host calls and checks all they returned. */
    private suspend fun QuickJs.evaluateHostCalls(calls: HostCalls, iterations: Int) {
        calls.unitCalls = 0
        calls.unitArgumentSum = 0L
        calls.byteArrayCalls = 0

        val byteSum = evaluate<Long>(
            """
            (function () {
                let sum = 0;
                for (let i = 0; i < $iterations; i++) {
                    if (noop(i) !== undefined) throw new Error('noop() returned a value at ' + i);
                    const sent = new Uint8Array([i & 255, (i >> 8) & 255, 7, 255]);
                    const back = flip(sent);
                    if (!(back instanceof Uint8Array) || back.length !== sent.length) {
                        throw new Error('flip() did not return the bytes at ' + i + ': ' + back);
                    }
                    for (let j = 0; j < back.length; j++) {
                        if (back[j] !== 255 - sent[j]) throw new Error('flip() is wrong at ' + i);
                        sum += back[j];
                    }
                }
                return sum;
            })();
            """.trimIndent()
        )

        var expectedByteSum = 0L
        var expectedArgumentSum = 0L
        for (i in 0 until iterations) {
            expectedByteSum += (255 - (i and 255)) + (255 - ((i shr 8) and 255)) + (255 - 7)
            expectedArgumentSum += i
        }
        assertEquals(expectedByteSum, byteSum)
        assertEquals(iterations, calls.unitCalls)
        assertEquals(expectedArgumentSum, calls.unitArgumentSum)
        assertEquals(iterations, calls.byteArrayCalls)
    }

    /** Threads that run until told to stop, and whose failures fail the test. */
    private class TestThreads {
        private val threads = mutableListOf<Thread>()
        private val failures = ConcurrentLinkedQueue<Throwable>()
        private val failed = CountDownLatch(1)
        private val stopped = AtomicBoolean(false)

        val keepRunning: Boolean get() = !stopped.get()

        fun start(name: String, block: () -> Unit) {
            // Daemon threads: one that is stuck in the runtime fails the test, and must not keep
            // the JVM from ending after it
            threads += thread(name = name, isDaemon = true) {
                try {
                    block()
                } catch (failure: Throwable) {
                    failures += failure
                    failed.countDown()
                }
            }
        }

        /** Tells the threads to end. */
        fun stop() {
            stopped.set(true)
        }

        /** Lets the threads run for [millis], or until one fails, then stops and checks them. */
        fun runFor(millis: Long) {
            failed.await(millis, TimeUnit.MILLISECONDS)
            stop()
            for (thread in threads) {
                thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                if (thread.isAlive) fail("Thread '${thread.name}' did not finish.")
            }
            val failure = failures.poll() ?: return
            failures.forEach(failure::addSuppressed)
            throw AssertionError("Thread failed: $failure", failure)
        }
    }

    private companion object {
        const val RUN_MILLIS = 3_000L
        const val TEARDOWN_ROUNDS = 300
        const val TIMEOUT_SECONDS = 60L
    }
}
