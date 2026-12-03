#if !defined(_WIN32) && !defined(_POSIX_C_SOURCE)
#define _POSIX_C_SOURCE 199309L
#endif

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <time.h>
#endif

#include "jni_bench_runner.h"

#define BENCH_ROUNDS 5
#define BENCH_ROUND_TARGET_NS 100000000ULL /* 100 ms */
#define BENCH_MAX_ITERS (1ULL << 24)

static volatile uint64_t g_blackhole = 0;

static uint64_t now_ns(void) {
#ifdef _WIN32
    static LARGE_INTEGER freq = {0};
    static LARGE_INTEGER start = {0};
    if (freq.QuadPart == 0) {
        QueryPerformanceFrequency(&freq);
        QueryPerformanceCounter(&start);
    }
    LARGE_INTEGER counter;
    QueryPerformanceCounter(&counter);
    int64_t ticks = counter.QuadPart - start.QuadPart;
    int64_t secs = ticks / freq.QuadPart;
    int64_t rem = ticks % freq.QuadPart;
    return (uint64_t) secs * 1000000000ULL +
           (uint64_t) ((rem * 1000000000LL) / freq.QuadPart);
#else
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000000000ULL + (uint64_t) ts.tv_nsec;
#endif
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *) a;
    double db = *(const double *) b;
    return (da > db) - (da < db);
}

static void format_duration(char *buf, size_t buf_size, double ns) {
    if (ns >= 1e6) {
        snprintf(buf, buf_size, "%.2f ms", ns / 1e6);
    } else if (ns >= 1e3) {
        snprintf(buf, buf_size, "%.2f us", ns / 1e3);
    } else {
        snprintf(buf, buf_size, "%.1f ns", ns);
    }
}

void jni_bench_run(
        JNIEnv *env,
        const char *name,
        JniBenchLoopFn loop_fn,
        void *ctx) {
    /* Calibrate iteration count */
    uint64_t iters = 1;
    for (;;) {
        uint64_t t0 = now_ns();
        uint64_t acc = loop_fn(env, ctx, iters);
        uint64_t elapsed = now_ns() - t0;
        g_blackhole ^= acc;
        if (elapsed >= BENCH_ROUND_TARGET_NS / 4 || iters >= BENCH_MAX_ITERS) {
            if (elapsed > 0) {
                double scale = (double) BENCH_ROUND_TARGET_NS / (double) elapsed;
                double scaled = (double) iters * scale;
                if (scaled >= (double) BENCH_MAX_ITERS) {
                    iters = BENCH_MAX_ITERS;
                } else if (scaled < 1.0) {
                    iters = 1;
                } else {
                    iters = (uint64_t) scaled;
                }
            }
            break;
        }
        iters *= 2;
    }

    /* Warmup */
    g_blackhole ^= loop_fn(env, ctx, iters);

    /* Measure */
    double samples[BENCH_ROUNDS];
    for (int r = 0; r < BENCH_ROUNDS; r++) {
        uint64_t t0 = now_ns();
        uint64_t acc = loop_fn(env, ctx, iters);
        uint64_t elapsed = now_ns() - t0;
        g_blackhole ^= acc;
        samples[r] = (double) elapsed / (double) iters;
    }

    qsort(samples, BENCH_ROUNDS, sizeof(double), cmp_double);

    char min_str[32];
    char med_str[32];
    char max_str[32];
    format_duration(min_str, sizeof(min_str), samples[0]);
    format_duration(med_str, sizeof(med_str), samples[BENCH_ROUNDS / 2]);
    format_duration(max_str, sizeof(max_str), samples[BENCH_ROUNDS - 1]);

    if (strlen(name) < 24) {
        printf("%-24stime:   [%s %s %s]\n\n", name, min_str, med_str, max_str);
    } else {
        printf("%s\n                        time:   [%s %s %s]\n\n",
               name, min_str, med_str, max_str);
    }
    fflush(stdout);
}

int main(void) {
    JavaVM *vm = NULL;
    JNIEnv *env = NULL;

    JavaVMOption options[1] = {{"-Xmx2g", NULL}};

    JavaVMInitArgs vm_args;
    vm_args.version = JNI_VERSION_1_8;
    vm_args.nOptions = 1;
    vm_args.options = options;
    vm_args.ignoreUnrecognized = JNI_FALSE;

    jint rc = JNI_CreateJavaVM(&vm, (void **) &env, &vm_args);
    if (rc != JNI_OK || vm == NULL || env == NULL) {
        fprintf(stderr, "JNI_CreateJavaVM failed (rc=%d)\n", (int) rc);
        return 1;
    }

    run_jni_string_util_benchmarks(env);

    (*vm)->DestroyJavaVM(vm);
    return 0;
}
