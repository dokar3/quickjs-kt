package com.dokar.quickjs.util

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import quickjs.qjs_lock_acquire
import quickjs.qjs_lock_create
import quickjs.qjs_lock_destroy
import quickjs.qjs_lock_release
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
internal actual class PlatformLock actual constructor() {
    private val handle: COpaquePointer = qjs_lock_create()
        ?: error("Failed to allocate native lock.")

    @Suppress("unused")
    private val cleaner = createCleaner(handle) { qjs_lock_destroy(it) }

    actual fun lock() {
        qjs_lock_acquire(handle)
    }

    actual fun unlock() {
        qjs_lock_release(handle)
    }
}
