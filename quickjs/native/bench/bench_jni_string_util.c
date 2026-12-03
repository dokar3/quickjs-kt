#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "jni_bench_runner.h"
#include "jni_string_util.h"

typedef struct StringBenchCase {
    const char *name;
    jstring jstr;
    char *utf8;
    size_t utf8_len;
} StringBenchCase;

static jchar *alloc_utf16_ascii(jsize len) {
    static const char pattern[] = "function_eval_propertyName_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ ";
    const size_t pat_len = sizeof(pattern) - 1;
    jchar *buf = (jchar *) malloc(((size_t) len + 1) * sizeof(jchar));
    if (buf == NULL) {
        fprintf(stderr, "Out of memory allocating ASCII benchmark case\n");
        exit(1);
    }
    for (jsize i = 0; i < len; i++) {
        buf[i] = (jchar) (unsigned char) pattern[(size_t) i % pat_len];
    }
    buf[len] = 0;
    return buf;
}

static jchar *alloc_utf16_cjk(jsize len) {
    static const jchar pattern[] = {
        0x4E2D, 0x6587, 0x6D4B, 0x8BD5, 0x5B57, 0x7B26, 0x4E32, 0x6027,
        0x80FD, 0x57FA, 0x51C6, 0x65E5, 0x672C, 0x8A9E, 0xD55C, 0xAE00
    };
    const size_t pat_len = sizeof(pattern) / sizeof(pattern[0]);
    jchar *buf = (jchar *) malloc(((size_t) len + 1) * sizeof(jchar));
    if (buf == NULL) {
        fprintf(stderr, "Out of memory allocating CJK benchmark case\n");
        exit(1);
    }
    for (jsize i = 0; i < len; i++) {
        buf[i] = pattern[(size_t) i % pat_len];
    }
    buf[len] = 0;
    return buf;
}

static jchar *alloc_utf16_mixed(jsize code_units) {
    jchar *buf = (jchar *) malloc(((size_t) code_units + 1) * sizeof(jchar));
    if (buf == NULL) {
        fprintf(stderr, "Out of memory allocating mixed benchmark case\n");
        exit(1);
    }
    jsize i = 0;
    uint32_t seq = 0;
    while (i < code_units) {
        uint32_t bucket = seq % 20;
        seq++;
        if (bucket < 15) {
            buf[i++] = (jchar) ('a' + (seq % 26));
        } else if (bucket < 17) {
            buf[i++] = (jchar) (0x00E0 + (seq % 24));
        } else if (bucket < 19 || i + 1 >= code_units) {
            buf[i++] = (jchar) (0x4E00 + (seq % 256));
        } else {
            uint32_t cp = (0x1F600 + (seq & 0x3F)) - 0x10000;
            buf[i++] = (jchar) (0xD800 + (cp >> 10));
            buf[i++] = (jchar) (0xDC00 + (cp & 0x3FF));
        }
    }
    buf[code_units] = 0;
    return buf;
}

static StringBenchCase make_case(JNIEnv *env, const char *name, jchar *utf16, jsize utf16_len) {
    jstring local = (*env)->NewString(env, utf16, utf16_len);
    free(utf16);
    if (local == NULL) {
        fprintf(stderr, "NewString failed for case %s\n", name);
        exit(1);
    }
    jstring global = (jstring) (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (global == NULL) {
        fprintf(stderr, "NewGlobalRef failed for case %s\n", name);
        exit(1);
    }

    JniUtf8String u8;
    if (!jni_string_to_utf8(env, global, &u8)) {
        fprintf(stderr, "jni_string_to_utf8 setup failed for case %s\n", name);
        exit(1);
    }

    StringBenchCase c;
    c.name = name;
    c.jstr = global;
    c.utf8 = u8.data;
    c.utf8_len = u8.length;
    return c;
}

static uint64_t bench_to_utf8_loop(JNIEnv *env, void *ctx, uint64_t iterations) {
    const StringBenchCase *c = (const StringBenchCase *) ctx;
    uint64_t acc = 0;
    for (uint64_t i = 0; i < iterations; i++) {
        JniUtf8String out;
        if (!jni_string_to_utf8(env, c->jstr, &out)) {
            fprintf(stderr, "jni_string_to_utf8 failed during benchmark %s\n", c->name);
            exit(1);
        }
        acc += (uint64_t) out.length + (out.length > 0 ? (uint64_t) (unsigned char) out.data[0] : 0);
        jni_utf8_string_release(&out);
    }
    return acc;
}

static uint64_t bench_from_utf8_loop(JNIEnv *env, void *ctx, uint64_t iterations) {
    const StringBenchCase *c = (const StringBenchCase *) ctx;
    uint64_t acc = 0;
    for (uint64_t i = 0; i < iterations; i++) {
        jstring s = jni_string_from_utf8(env, c->utf8, c->utf8_len);
        if (s == NULL) {
            fprintf(stderr, "jni_string_from_utf8 failed during benchmark %s\n", c->name);
            exit(1);
        }
        acc += (uint64_t) (uintptr_t) s;
        (*env)->DeleteLocalRef(env, s);
    }
    return acc;
}

typedef struct StringBenchSpec {
    const char *name;
    jchar *(*alloc_fn)(jsize len);
    jsize len;
} StringBenchSpec;

void run_jni_string_util_benchmarks(JNIEnv *env) {
    static const StringBenchSpec specs[] = {
        {"ascii_16", alloc_utf16_ascii, 16},
        {"ascii_256", alloc_utf16_ascii, 256},
        {"mixed_1k", alloc_utf16_mixed, 1024},
        {"ascii_16k", alloc_utf16_ascii, 16384},
        {"cjk_16k", alloc_utf16_cjk, 16384},
        {"ascii_256k", alloc_utf16_ascii, 262144},
        {"ascii_512k", alloc_utf16_ascii, 524288},
        {"cjk_512k", alloc_utf16_cjk, 524288},
        {"ascii_1m", alloc_utf16_ascii, 1048576},
        {"cjk_1m", alloc_utf16_cjk, 1048576},
        {"mixed_1m", alloc_utf16_mixed, 1048576},
        {"ascii_5m", alloc_utf16_ascii, 5242880},
        {"mixed_5m", alloc_utf16_mixed, 5242880},
    };
    const size_t n = sizeof(specs) / sizeof(specs[0]);
    StringBenchCase *cases = (StringBenchCase *) malloc(n * sizeof(StringBenchCase));
    if (cases == NULL) {
        fprintf(stderr, "Out of memory allocating benchmark case table\n");
        exit(1);
    }

    for (size_t i = 0; i < n; i++) {
        cases[i] = make_case(env, specs[i].name, specs[i].alloc_fn(specs[i].len), specs[i].len);
    }

    for (size_t i = 0; i < n; i++) {
        char label[64];
        snprintf(label, sizeof(label), "jni_string_to_utf8/%s", cases[i].name);
        jni_bench_run(env, label, bench_to_utf8_loop, &cases[i]);
    }

    for (size_t i = 0; i < n; i++) {
        char label[64];
        snprintf(label, sizeof(label), "jni_string_from_utf8/%s", cases[i].name);
        jni_bench_run(env, label, bench_from_utf8_loop, &cases[i]);
    }

    for (size_t i = 0; i < n; i++) {
        (*env)->DeleteGlobalRef(env, cases[i].jstr);
        free(cases[i].utf8);
    }
    free(cases);
}
