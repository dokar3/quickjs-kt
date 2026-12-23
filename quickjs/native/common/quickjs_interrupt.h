#ifndef QJS_KT_QUICKJS_INTERRUPT_H
#define QJS_KT_QUICKJS_INTERRUPT_H

#include <stdint.h>

/*
 * Evaluation interrupt support on top of JS_SetInterruptHandler().
 * Requires "quickjs.h" to be included first.
 *
 * The handler only reads a few atomic fields, so it's cheap to call on
 * every check and safe to flag from other threads without locks.
 */

/* Install the handler after JS_NewRuntime(). Returns the state handle, NULL on OOM. */
void *qjs_interrupt_install(JSRuntime *rt);

/* Unregister the handler and free the state. Call before JS_FreeRuntime(). */
void qjs_interrupt_free(JSRuntime *rt, void *state);

/* Abort the running evaluation at its next interrupt check. */
void qjs_interrupt_request(void *state);

/* Clear the flags and set the deadline to now + timeout_ms (<= 0 for none). */
void qjs_interrupt_reset(void *state, int64_t timeout_ms);

/* 1 if native code should stop recursing: the current thread is almost out of stack. */
int qjs_thread_stack_exhausted(void);

/* Set the max and reserved stack sizes in the state, and apply the thread-capped limit unless interrupted. */
void qjs_set_max_stack_size(JSRuntime *rt, void *state,
                            size_t max_stack_size, size_t reserved_stack_size);

/* Apply state's max stack size capped by the current thread's remaining stack minus reserve, unless interrupted. */
void qjs_update_stack_limit_if_not_interrupted(JSRuntime *rt, void *state);

/* 1 if the handler aborted an evaluation since the last reset. */
int qjs_interrupt_fired(void *state);

/* Poll the interrupt state outside the bytecode loop, latching fired if due. */
int qjs_interrupt_poll(void *state);

/* If an interrupt is due, latch fired, replace any pending exception with an uncatchable JS InternalError("interrupted"), and return 1. */
int qjs_interrupt_check_or_throw(JSContext *ctx, void *state);

/* Post-callback check: returns result unchanged, or frees it and returns JS_EXCEPTION if an interrupt is due. */
JSValue qjs_interrupt_check_result(JSContext *ctx, void *state, JSValue result);

/* Drain pending runtime jobs without executing queued JS functions, then restore the thread-capped max stack size from state. */
void qjs_interrupt_clear_pending_jobs(JSRuntime *rt, void *state);

#endif // QJS_KT_QUICKJS_INTERRUPT_H
