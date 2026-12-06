package com.dokar.quickjs.internal

import com.dokar.quickjs.QuickJs

private val bindingCallbackSlot = ThreadLocal<Any?>()

internal actual fun <T> withBindingCallback(quickJs: QuickJs, block: () -> T): T {
    val previous = bindingCallbackSlot.get()
    if (previous == null) {
        bindingCallbackSlot.set(quickJs)
        return try {
            block()
        } finally {
            bindingCallbackSlot.remove()
        }
    }
    @Suppress("UNCHECKED_CAST")
    val stack = (previous as? ArrayDeque<QuickJs>) ?: ArrayDeque<QuickJs>(4).also {
        it.addLast(previous as QuickJs)
        bindingCallbackSlot.set(it)
    }
    stack.addLast(quickJs)
    return try {
        block()
    } finally {
        stack.removeLast()
        if (stack.size == 1) {
            bindingCallbackSlot.set(stack.first())
        }
    }
}

internal actual fun isInBindingCallback(quickJs: QuickJs): Boolean {
    val entry = bindingCallbackSlot.get() ?: return false
    if (entry is QuickJs) return entry === quickJs
    @Suppress("UNCHECKED_CAST")
    return (entry as ArrayDeque<QuickJs>).any { it === quickJs }
}
