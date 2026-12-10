#ifndef QJS_KT_QUICKJS_LOCK_H
#define QJS_KT_QUICKJS_LOCK_H

/* Recursive platform mutex (CRITICAL_SECTION on Windows, PTHREAD_MUTEX_RECURSIVE on POSIX). */
void *qjs_lock_create(void);

void qjs_lock_destroy(void *lock);

void qjs_lock_acquire(void *lock);

void qjs_lock_release(void *lock);

#endif // QJS_KT_QUICKJS_LOCK_H
