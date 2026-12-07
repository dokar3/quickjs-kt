package com.dokar.quickjs.bridge

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import quickjs.JSRuntime
import quickjs.JS_GetRuntimeOpaque
import quickjs.JS_SetRuntimeOpaque
import quickjs.JS_UpdateStackTop

/*
 * The engine counts the stack limit from the place the stack was at when it was last told, with
 * JS_UpdateStackTop. It must be told on every way in from outside, and must not be told while a
 * host function is running: the call of a host function comes from a script that is still on the
 * stack, and counting from there anew would give that script the whole limit again. A recursion
 * that calls such a host function at every level would never reach its limit, and would end the
 * process when the stack of the thread runs out instead.
 *
 * How many host functions are running is kept with the runtime, in the place the engine has for
 * the data of its user.
 */

/** Gives [runtime] its count of running host functions. Undone by [freeHostCallCounter]. */
@OptIn(ExperimentalForeignApi::class)
internal fun newHostCallCounter(runtime: CPointer<JSRuntime>) {
    val counter = nativeHeap.alloc<IntVar>()
    counter.value = 0
    JS_SetRuntimeOpaque(runtime, counter.ptr)
}

/** Call it before the runtime is freed. */
@OptIn(ExperimentalForeignApi::class)
internal fun freeHostCallCounter(runtime: CPointer<JSRuntime>) {
    val counter = JS_GetRuntimeOpaque(runtime)?.reinterpret<IntVar>() ?: return
    JS_SetRuntimeOpaque(runtime, null)
    nativeHeap.free(counter)
}

/** Runs [block], a host function that a script has called, and counts it while it runs. */
@OptIn(ExperimentalForeignApi::class)
internal inline fun <T> countingHostCall(runtime: CPointer<JSRuntime>, block: () -> T): T {
    val counter = JS_GetRuntimeOpaque(runtime)?.reinterpret<IntVar>()?.pointed
    if (counter != null) counter.value++
    try {
        return block()
    } finally {
        if (counter != null) counter.value--
    }
}

/** Tells the engine where the stack is now, unless a host function is running. */
@OptIn(ExperimentalForeignApi::class)
internal fun updateStackTop(runtime: CPointer<JSRuntime>?) {
    val counter = JS_GetRuntimeOpaque(runtime)?.reinterpret<IntVar>()?.pointed
    if (counter == null || counter.value == 0) {
        JS_UpdateStackTop(runtime)
    }
}
