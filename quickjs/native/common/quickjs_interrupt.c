#include <stdlib.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <time.h>
#endif

#include "quickjs.h"
#include "quickjs_interrupt.h"

typedef struct QjsInterruptState {
    int requested;
    int fired;
    // Monotonic millis, 0 = no deadline
    int64_t deadline_ms;
    // Millis left when the deadline was paused, 0 = not paused
    int64_t paused_left_ms;
} QjsInterruptState;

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
        s->paused_left_ms = 0;
        __atomic_store_n(&s->requested, 0, __ATOMIC_RELEASE);
        __atomic_store_n(&s->fired, 0, __ATOMIC_RELEASE);
    }
}

void qjs_interrupt_pause_deadline(void *state) {
    QjsInterruptState *s = state;
    if (s == NULL) {
        return;
    }
    int64_t deadline = __atomic_load_n(&s->deadline_ms, __ATOMIC_ACQUIRE);
    int64_t left = deadline - qjs_now_ms();
    // A deadline that has passed stays, so the next check fires
    if (deadline > 0 && left > 0) {
        s->paused_left_ms = left;
        __atomic_store_n(&s->deadline_ms, 0, __ATOMIC_RELEASE);
    }
}

void qjs_interrupt_resume_deadline(void *state) {
    QjsInterruptState *s = state;
    if (s != NULL && s->paused_left_ms > 0) {
        __atomic_store_n(&s->deadline_ms, qjs_now_ms() + s->paused_left_ms, __ATOMIC_RELEASE);
        s->paused_left_ms = 0;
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

void qjs_interrupt_clear_pending_jobs(JSRuntime *rt, int64_t max_stack_size) {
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
    JS_SetMaxStackSize(rt, max_stack_size > 0 ? (size_t) max_stack_size : 0);
    JS_UpdateStackTop(rt);
}
