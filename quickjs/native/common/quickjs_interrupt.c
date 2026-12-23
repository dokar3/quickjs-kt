#ifndef _WIN32
#define _GNU_SOURCE // pthread_getattr_np()
#endif

#include <stdlib.h>
#include <stdint.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <pthread.h>
#include <time.h>
#endif

#include "quickjs.h"
#include "quickjs_interrupt.h"

typedef struct QjsInterruptState {
    int requested;
    int fired;
    // Monotonic millis, 0 = no deadline
    int64_t deadline_ms;
    // 0 = no limit
    size_t max_stack_size;
    // Stack kept below the thread limit for host calls and guard pages
    size_t reserved_stack_size;
} QjsInterruptState;

// Minimum stack remaining before nested value conversion aborts, independent of reserved_stack_size.
// Values sit above measured failure points with headroom for frame variance.
// Thresholds are measured in https://github.com/dokar3/quickjs-kt/pull/323
#ifdef QJS_WITH_JNI
#if defined(__APPLE__) || defined(__ANDROID__)
// macOS arm64 JVM (16 KB pages): 144 KB passed, 128 KB threw StackOverflowError.
#define QJS_EXHAUSTED_STACK_THRESHOLD (192 * 1024)
#elif defined(_WIN32)
// Windows x64 JVM: 48 KB passed, 32 KB threw StackOverflowError.
#define QJS_EXHAUSTED_STACK_THRESHOLD (96 * 1024)
#else
// Linux x64 JVM: 112 KB passed, 96 KB threw StackOverflowError.
#define QJS_EXHAUSTED_STACK_THRESHOLD (160 * 1024)
#endif
#else
#if defined(_WIN32)
// Windows x64 Native (debug): 48 KB passed, 32 KB overflowed.
#define QJS_EXHAUSTED_STACK_THRESHOLD (80 * 1024)
#else
// Linux x64 (16 KB), macOS arm64 (24 KB), iOS/tvOS sim arm64 (32 KB) Native (debug).
#define QJS_EXHAUSTED_STACK_THRESHOLD (64 * 1024)
#endif
#endif

/* The lowest address of the current thread's stack, 0 if unknown. */
static uintptr_t qjs_thread_stack_low(void) {
    static _Thread_local uintptr_t low = 0;
    if (low != 0) {
        return low;
    }
#if defined(_WIN32)
    ULONG_PTR stack_low = 0, stack_high = 0;
    GetCurrentThreadStackLimits(&stack_low, &stack_high);
    low = (uintptr_t) stack_low;
#elif defined(__APPLE__)
    pthread_t self = pthread_self();
    low = (uintptr_t) pthread_get_stackaddr_np(self) - pthread_get_stacksize_np(self);
#else
    pthread_attr_t attr;
    if (pthread_getattr_np(pthread_self(), &attr) == 0) {
        void *addr = NULL;
        size_t size = 0;
        if (pthread_attr_getstack(&attr, &addr, &size) == 0) {
            low = (uintptr_t) addr;
        }
        pthread_attr_destroy(&attr);
    }
#endif
    return low;
}

/* The max stack size, or less if the current thread has less stack left. */
static size_t qjs_thread_max_stack_size(size_t max_stack_size, size_t reserved_stack_size) {
    uintptr_t low = qjs_thread_stack_low();
    uintptr_t sp = (uintptr_t) __builtin_frame_address(0);
    if (max_stack_size == 0 || low == 0 || sp <= low) {
        return max_stack_size;
    }
    size_t left = sp - low;
    // 1, not 0: 0 disables the check
    size_t usable = left > reserved_stack_size ? left - reserved_stack_size : 1;
    return usable < max_stack_size ? usable : max_stack_size;
}

static int64_t qjs_now_ms(void) {
#ifdef _WIN32
    return (int64_t) GetTickCount64();
#else
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
#endif
}

static int qjs_interrupt_handler(JSRuntime *rt, void *opaque) {
    QjsInterruptState *state = (QjsInterruptState *) opaque;
    if (state == NULL) {
        return 0;
    }
    int fire = __atomic_load_n(&state->fired, __ATOMIC_ACQUIRE) ||
               __atomic_load_n(&state->requested, __ATOMIC_ACQUIRE);
    if (!fire) {
        int64_t deadline = __atomic_load_n(&state->deadline_ms, __ATOMIC_ACQUIRE);
        fire = deadline > 0 && qjs_now_ms() >= deadline;
    }
    if (!fire) {
        return 0;
    }
    __atomic_store_n(&state->fired, 1, __ATOMIC_RELEASE);
    if (rt != NULL) {
        // Promise constructors and async functions swallow the uncatchable
        // error into a rejected promise, and QuickJS rearms its interrupt
        // counter on every poll. A caller looping over them would never see
        // the interrupt, so make any further JS call fail on entry until
        // qjs_interrupt_clear_pending_jobs() restores the stack size.
        JS_SetMaxStackSize(rt, 1);
    }
    return 1;
}

void *qjs_interrupt_install(JSRuntime *rt) {
    QjsInterruptState *state = calloc(1, sizeof(QjsInterruptState));
    if (state == NULL) {
        return NULL;
    }
    JS_SetInterruptHandler(rt, qjs_interrupt_handler, state);
    return state;
}

void qjs_interrupt_free(JSRuntime *rt, void *state) {
    JS_SetInterruptHandler(rt, NULL, NULL);
    free(state);
}

void qjs_interrupt_request(void *state) {
    if (state != NULL) {
        __atomic_store_n(&((QjsInterruptState *) state)->requested, 1, __ATOMIC_RELEASE);
    }
}

void qjs_interrupt_reset(void *state, int64_t timeout_ms) {
    QjsInterruptState *s = state;
    if (s != NULL) {
        int64_t deadline = timeout_ms > 0 ? qjs_now_ms() + timeout_ms : 0;
        __atomic_store_n(&s->deadline_ms, deadline, __ATOMIC_RELEASE);
        __atomic_store_n(&s->requested, 0, __ATOMIC_RELEASE);
        __atomic_store_n(&s->fired, 0, __ATOMIC_RELEASE);
    }
}

int qjs_thread_stack_exhausted(void) {
    uintptr_t low = qjs_thread_stack_low();
    uintptr_t sp = (uintptr_t) __builtin_frame_address(0);
    return low != 0 && (sp <= low || sp - low < QJS_EXHAUSTED_STACK_THRESHOLD);
}

void qjs_update_stack_limit_if_not_interrupted(JSRuntime *rt, void *state) {
    // The interrupt handler sets the stack limit to 1 to make every JS call fail after an interrupt
    if (state != NULL && !qjs_interrupt_fired(state)) {
        QjsInterruptState *s = (QjsInterruptState *) state;
        JS_SetMaxStackSize(rt, qjs_thread_max_stack_size(s->max_stack_size, s->reserved_stack_size));
    }
}

void qjs_set_max_stack_size(JSRuntime *rt, void *state,
                            size_t max_stack_size, size_t reserved_stack_size) {
    if (state != NULL) {
        QjsInterruptState *s = (QjsInterruptState *) state;
        s->max_stack_size = max_stack_size;
        s->reserved_stack_size = reserved_stack_size;
        qjs_update_stack_limit_if_not_interrupted(rt, state);
    } else {
        JS_SetMaxStackSize(rt, qjs_thread_max_stack_size(max_stack_size, reserved_stack_size));
    }
}

int qjs_interrupt_fired(void *state) {
    return state != NULL &&
           __atomic_load_n(&((QjsInterruptState *) state)->fired, __ATOMIC_ACQUIRE) != 0;
}

int qjs_interrupt_poll(void *state) {
    return qjs_interrupt_handler(NULL, state);
}

int qjs_interrupt_check_or_throw(JSContext *ctx, void *state) {
    if (ctx == NULL || !qjs_interrupt_poll(state)) {
        return 0;
    }
    // Replace any pending (catchable) error, e.g. one raised by a host callback.
    JS_FreeValue(ctx, JS_GetException(ctx));
    JS_ThrowInternalError(ctx, "interrupted");
    JS_SetUncatchableException(ctx, 1);
    return 1;
}

JSValue qjs_interrupt_check_result(JSContext *ctx, void *state, JSValue result) {
    if (!qjs_interrupt_check_or_throw(ctx, state)) {
        return result;
    }
    JS_FreeValue(ctx, result);
    return JS_EXCEPTION;
}

static char *qjs_abort_module_normalize(JSContext *ctx,
                                        const char *module_base_name,
                                        const char *module_name,
                                        void *opaque) {
    (void) module_base_name;
    (void) module_name;
    (void) opaque;
    JS_ThrowInternalError(ctx, "interrupted");
    JS_SetUncatchableException(ctx, 1);
    return NULL;
}

void qjs_interrupt_clear_pending_jobs(JSRuntime *rt, void *state) {
    if (rt == NULL) {
        return;
    }
    if (JS_IsJobPending(rt)) {
        JS_SetModuleLoaderFunc(rt, qjs_abort_module_normalize, NULL, NULL);
        JS_UpdateStackTop(rt);
        JS_SetMaxStackSize(rt, 1);
        while (JS_IsJobPending(rt)) {
            JSContext *ctx = NULL;
            JS_ExecutePendingJob(rt, &ctx);
            if (ctx != NULL) {
                JS_FreeValue(ctx, JS_GetException(ctx));
            }
        }
    }
    // Always restore: the interrupt handler may have limited the stack.
    JS_UpdateStackTop(rt);
    if (state != NULL) {
        QjsInterruptState *s = (QjsInterruptState *) state;
        JS_SetMaxStackSize(rt, qjs_thread_max_stack_size(s->max_stack_size, s->reserved_stack_size));
    } else {
        JS_SetMaxStackSize(rt, 0);
    }
}
