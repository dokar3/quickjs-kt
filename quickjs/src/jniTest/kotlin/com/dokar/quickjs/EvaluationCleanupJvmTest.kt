package com.dokar.quickjs

import com.dokar.quickjs.binding.function
import com.dokar.quickjs.util.PlatformLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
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
            var released: AtomicBoolean? = null
            lateinit var cancelledEvaluation: kotlinx.coroutines.Job
            quickJs.function("holdBeforeRegister") {
                // Hold jobsLock once evalBlock() is running so cancellation hits registration.
                released = quickJs.holdJobsLock(whileHeld = { cancelledEvaluation.cancel() })
            }
            cancelledEvaluation = launch {
                quickJs.evaluate<Any?>("holdBeforeRegister(); await new Promise(() => {})")
            }
            runCurrent()
            assertTrue(released?.get() == true, "The evaluation did not wait for the lock")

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
    fun cancelledEvaluationReleasesResultHandleWhenJobsLockIsContended() = runTest {
        val quickJs = QuickJs.create(StandardTestDispatcher(testScheduler))
        try {
            val evaluation = launch {
                quickJs.evaluate<Any?>("await new Promise(() => {})")
            }
            runCurrent()
            assertEquals(1, quickJs.activeEvaluateResults().size)

            val released = quickJs.holdJobsLock()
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
    private fun QuickJs.holdJobsLock(whileHeld: () -> Unit = {}): AtomicBoolean {
        val lock = jobsLock()
        val acquired = CountDownLatch(1)
        val released = AtomicBoolean(false)
        thread {
            lock.lock()
            try {
                acquired.countDown()
                Thread.sleep(200)
                whileHeld()
                Thread.sleep(200)
                released.set(true)
            } finally {
                lock.unlock()
            }
        }
        acquired.await()
        return released
    }

    private fun QuickJs.jobsLock(): PlatformLock {
        return javaClass.getDeclaredField("jobsLock").let { field ->
            field.isAccessible = true
            field.get(this) as PlatformLock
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
