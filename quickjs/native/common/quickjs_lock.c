#include <stdlib.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <pthread.h>
#endif

#include "quickjs_lock.h"

void *qjs_lock_create(void) {
#ifdef _WIN32
    CRITICAL_SECTION *cs = (CRITICAL_SECTION *) malloc(sizeof(CRITICAL_SECTION));
    if (cs == NULL) {
        return NULL;
    }
    InitializeCriticalSection(cs);
    return cs;
#else
    pthread_mutex_t *mutex = (pthread_mutex_t *) malloc(sizeof(pthread_mutex_t));
    if (mutex == NULL) {
        return NULL;
    }
    pthread_mutexattr_t attr;
    if (pthread_mutexattr_init(&attr) != 0) {
        free(mutex);
        return NULL;
    }
    if (pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE) != 0 ||
        pthread_mutex_init(mutex, &attr) != 0) {
        pthread_mutexattr_destroy(&attr);
        free(mutex);
        return NULL;
    }
    pthread_mutexattr_destroy(&attr);
    return mutex;
#endif
}

void qjs_lock_destroy(void *lock) {
    if (lock == NULL) {
        return;
    }
#ifdef _WIN32
    DeleteCriticalSection((CRITICAL_SECTION *) lock);
#else
    pthread_mutex_destroy((pthread_mutex_t *) lock);
#endif
    free(lock);
}

void qjs_lock_acquire(void *lock) {
    if (lock == NULL) {
        return;
    }
#ifdef _WIN32
    EnterCriticalSection((CRITICAL_SECTION *) lock);
#else
    pthread_mutex_lock((pthread_mutex_t *) lock);
#endif
}

void qjs_lock_release(void *lock) {
    if (lock == NULL) {
        return;
    }
#ifdef _WIN32
    LeaveCriticalSection((CRITICAL_SECTION *) lock);
#else
    pthread_mutex_unlock((pthread_mutex_t *) lock);
#endif
}
