package com.dokar.quickjs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EvaluationCleanupJvmTest {
    @Test
    fun cancelledEvaluationReleasesResultHandleBeforeRegistration() = runTest {
        val quickJs = QuickJs.create(StandardTestDispatcher(testScheduler))
        try {
            val cancelledEvaluation = launch {
                quickJs.evaluate<Any?>("await new Promise(() => {})")
            }
            // Cancelled while it waits for the lock to register its result
            val released = quickJs.holdJobsMutex(whileHeld = { cancelledEvaluation.cancel() })
            runCurrent()
            assertTrue(released.get(), "The evaluation did not wait for the lock")

            cancelledEvaluation.join()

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

            val released = quickJs.holdJobsMutex()
            evaluation.cancel()
            runCurrent()
            assertTrue(released.get(), "The clean-up did not wait for the lock")

            evaluation.join()

            assertEquals(0, quickJs.activeEvaluateResults().size)
        } finally {
            quickJs.close()
        }
    }

    /**
     * Holds the lock on the jobs for a while and lets go on another thread: a thread that waits
     * for this lock is kept by the wait. The result tells whether the lock has been let go.
     */
    private fun QuickJs.holdJobsMutex(whileHeld: () -> Unit = {}): AtomicBoolean {
        val mutex = jobsMutex()
        val released = AtomicBoolean(false)
        assertTrue(mutex.tryLock())
        thread {
            Thread.sleep(200)
            whileHeld()
            Thread.sleep(200)
            released.set(true)
            mutex.unlock()
        }
        return released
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
}
