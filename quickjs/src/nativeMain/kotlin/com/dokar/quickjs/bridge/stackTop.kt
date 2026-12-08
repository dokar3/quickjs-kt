package com.dokar.quickjs.bridge

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import quickjs.JSRuntime
import quickjs.JS_UpdateStackTop

/**
 * Tells the engine where the stack is now: that is the place it counts the stack limit from.
 *
 * Not [insideHostCall]. The script that called the host function is still on the stack, and
 * counting from here anew would give it the whole limit again.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun updateStackTop(runtime: CPointer<JSRuntime>?, insideHostCall: Boolean) {
    if (!insideHostCall) {
        JS_UpdateStackTop(runtime)
    }
}
