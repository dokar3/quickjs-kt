package com.dokar.quickjs

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The lock on the jobs is contended here from another thread, which is the only way it can be: the
 * runtime takes it for a few statements at a time and never keeps it across a suspension. An
 * evaluation that finds it taken waits without giving its thread up, so these tests cannot hold it
 * on the thread of the evaluation, as they did when the evaluation suspended to wait for it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvaluationCleanupJvmTest {
    @Test
    fun cancelledEvaluationReleasesResultHandleBeforeRegistration() = runTest {
        val quickJs = QuickJs.create(StandardTestDispatcher(testScheduler))
        try {
            val cancelledEvaluation = launch(start = CoroutineStart.LAZY) {
                quickJs.evaluate<Any?>("await new Promise(() => {})")
            }
            // The evaluation is cancelled while it waits for the lock to register its result. This
            // thread is kept by that wait, and the one that holds the lock cannot do it either:
            // cancelling takes the lock, to cancel the async functions of the evaluation
            val holder = quickJs.holdJobsMutex(
                whileHeld = { thread(isDaemon = true) { cancelledEvaluation.cancel() } },
            )
            cancelledEvaluation.start()
            runCurrent()
            assertTrue(holder.released.get(), "The evaluation did not wait for the lock")

            cancelledEvaluation.join()
            assertTrue(cancelledEvaluation.isCancelled)

            val nextEvaluation = launch {
                quickJs.evaluate<Any?>("await new Promise(() => {})")
            }
            runCurrent()
            assertEquals(setOf(0L), quickJs.activeEvaluateResults())

            nextEvaluation.cancel()
            nextEvaluation.join()
        } finally {
            quickJs.close()
        }
    }

    @Test
    fun cancelledEvaluationReleasesResultHandleWhenJobsMutexIsContended() = runTest {
        val quickJs = QuickJs.create(StandardTestDispatcher(testScheduler))
        try {
            val evaluation = launch {
                quickJs.evaluate<Any?>("await new Promise(() => {})")
            }
            runCurrent()
            assertEquals(1, quickJs.activeEvaluateResults().size)

            val holder = quickJs.holdJobsMutex()
            evaluation.cancel()
            // The clean-up of the evaluation runs here, and waits for the lock
            runCurrent()
            assertTrue(holder.released.get(), "The clean-up did not wait for the lock")

            evaluation.join()
            assertEquals(0, quickJs.activeEvaluateResults().size)
        } finally {
            quickJs.close()
        }
    }

    private class Holder(val released: AtomicBoolean)

    /**
     * Takes the lock on the jobs on another thread and keeps it for a while, long enough for the
     * caller to run into it. Returns once the lock is held. [whileHeld] runs half way through.
     */
    private fun QuickJs.holdJobsMutex(whileHeld: () -> Unit = {}): Holder {
        val mutex = jobsMutex()
        val locked = CountDownLatch(1)
        val released = AtomicBoolean(false)
        thread(name = "jobs-mutex-holder", isDaemon = true) {
            while (!mutex.tryLock()) Thread.yield()
            try {
                locked.countDown()
                Thread.sleep(HOLD_MILLIS / 2)
                whileHeld()
                Thread.sleep(HOLD_MILLIS / 2)
            } finally {
                released.set(true)
                mutex.unlock()
            }
        }
        locked.await()
        return Holder(released)
    }

    private fun QuickJs.jobsMutex(): Mutex {
        return javaClass.getDeclaredField("jobsMutex").let { field ->
            field.isAccessible = true
            field.get(this) as Mutex
        }
    }

    private fun QuickJs.activeEvaluateResults(): Set<Long> {
        return javaClass.getDeclaredField("activeEvaluateResults").let { field ->
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (field.get(this) as Set<Long>).toSet()
        }
    }

    private companion object {
        const val HOLD_MILLIS = 400L
    }
}
