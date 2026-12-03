#ifndef QJS_KT_JNI_BENCH_RUNNER_H
#define QJS_KT_JNI_BENCH_RUNNER_H

#include <stdint.h>
#include "jni.h"

typedef uint64_t (*JniBenchLoopFn)(JNIEnv *env, void *ctx, uint64_t iterations);

void jni_bench_run(
    JNIEnv *env,
    const char *name,
    JniBenchLoopFn loop_fn,
    void *ctx
);

void run_jni_string_util_benchmarks(JNIEnv *env);

#endif // QJS_KT_JNI_BENCH_RUNNER_H
