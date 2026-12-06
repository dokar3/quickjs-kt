package com.dokar.quickjs.internal

import com.dokar.quickjs.QuickJs
import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var currentBindingCallback: QuickJs? = null

@ThreadLocal
private var bindingCallbackOverflow: ArrayDeque<QuickJs>? = null

internal actual fun <T> withBindingCallback(quickJs: QuickJs, block: () -> T): T {
    val previous = currentBindingCallback
    if (previous == null) {
        currentBindingCallback = quickJs
        return try {
            block()
        } finally {
            currentBindingCallback = null
        }
    }
    val overflow = bindingCallbackOverflow ?: ArrayDeque<QuickJs>(4).also {
        bindingCallbackOverflow = it
    }
    overflow.addLast(previous)
    currentBindingCallback = quickJs
    return try {
        block()
    } finally {
        currentBindingCallback = overflow.removeLast()
        if (overflow.isEmpty()) {
            bindingCallbackOverflow = null
        }
    }
}

internal actual fun isInBindingCallback(quickJs: QuickJs): Boolean {
    if (currentBindingCallback === quickJs) return true
    val overflow = bindingCallbackOverflow ?: return false
    return overflow.any { it === quickJs }
}
