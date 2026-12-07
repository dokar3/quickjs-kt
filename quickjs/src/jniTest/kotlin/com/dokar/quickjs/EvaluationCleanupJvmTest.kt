package com.dokar.quickjs

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
            // cancelling takes the lock, to cancel the async functions of the evaluation. So a
            // third thread cancels, and the lock is kept until it has
            val holder = quickJs.holdJobsMutexUntilWaitedFor(
                waiting = Thread.currentThread(),
                whileWaitedFor = {
                    thread(isDaemon = true) { cancelledEvaluation.cancel() }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
                    while (!cancelledEvaluation.isCancelled && System.nanoTime() < deadline) Thread.yield()
                },
            )
            cancelledEvaluation.start()
            runCurrent()
            assertTrue(holder.waitedFor.get(), "The evaluation did not wait for the lock")
            assertTrue(cancelledEvaluation.isCancelled, "The evaluation was not cancelled while it waited")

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
            quickJs.closeUnlessTheJobsLockIsKept()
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

            // Cancelling takes the lock for a moment, and so does the clean-up of the
            // evaluation, which runs here. The lock is kept until this thread waits for it
            val holder = quickJs.holdJobsMutexUntilWaitedFor(waiting = Thread.currentThread())
            evaluation.cancel()
            runCurrent()
            assertTrue(holder.waitedFor.get(), "Neither the cancellation nor the clean-up waited for the lock")

            evaluation.join()
            assertEquals(0, quickJs.activeEvaluateResults().size)
        } finally {
            quickJs.closeUnlessTheJobsLockIsKept()
        }
    }

    /** [waitedFor] says whether the thread that was to wait for the lock was seen to. */
    private class Holder(val waitedFor: AtomicBoolean)

    /**
     * Takes the lock on the jobs on another thread and keeps it until the thread [waiting] waits
     * for it, then runs [whileWaitedFor] and lets go. Returns once the lock is held.
     *
     * A thread that waits for this lock does not suspend or block: it tries the lock and gives
     * its time slice up, again and again, and that is where its stack shows it.
     *
     * Nothing here waits without an end: a lock that the runtime did not give back, or a thread
     * that never comes to wait, fails the test.
     */
    private fun QuickJs.holdJobsMutexUntilWaitedFor(
        waiting: Thread,
        whileWaitedFor: () -> Unit = {},
    ): Holder {
        val mutex = jobsMutex()
        val locked = CountDownLatch(1)
        val waitedFor = AtomicBoolean(false)
        thread(name = "jobs-mutex-holder", isDaemon = true) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (!mutex.tryLock()) {
                if (System.nanoTime() > deadline) return@thread
                Thread.yield()
            }
            try {
                locked.countDown()
                while (System.nanoTime() < deadline) {
                    if (waiting.stackTrace.any { it.methodName == "yieldThread" }) {
                        waitedFor.set(true)
                        whileWaitedFor()
                        break
                    }
                    Thread.yield()
                }
            } finally {
                mutex.unlock()
            }
        }
        assertTrue(
            locked.await(WAIT_SECONDS, TimeUnit.SECONDS),
            "The lock on the jobs was not free: the runtime has kept it",
        )
        return Holder(waitedFor)
    }

    /**
     * Closes the runtime, unless the lock on the jobs does not come free: close() waits for that
     * lock without an end, and a test that failed because the runtime kept it would hang here.
     */
    private fun QuickJs.closeUnlessTheJobsLockIsKept() {
        val mutex = jobsMutex()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!mutex.tryLock()) {
            if (System.nanoTime() > deadline) return
            Thread.yield()
        }
        mutex.unlock()
        close()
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
        /** For one wait, so that what is stuck fails the test instead of hanging the build. */
        const val WAIT_SECONDS = 30L
    }
}
