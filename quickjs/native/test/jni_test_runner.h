#ifndef QJS_KT_JNI_TEST_RUNNER_H
#define QJS_KT_JNI_TEST_RUNNER_H

#include <stddef.h>
#include <stdint.h>
#include "jni.h"

#if defined(__GNUC__) || defined(__clang__)
#define JNI_TEST_NORETURN __attribute__((noreturn))
#if defined(__MINGW32__) && !defined(__clang__)
#define JNI_TEST_PRINTF(fmt_idx, arg_idx) __attribute__((format(gnu_printf, fmt_idx, arg_idx)))
#else
#define JNI_TEST_PRINTF(fmt_idx, arg_idx) __attribute__((format(printf, fmt_idx, arg_idx)))
#endif
#elif defined(_MSC_VER)
#define JNI_TEST_NORETURN __declspec(noreturn)
#define JNI_TEST_PRINTF(fmt_idx, arg_idx)
#else
#define JNI_TEST_NORETURN
#define JNI_TEST_PRINTF(fmt_idx, arg_idx)
#endif

typedef void (*JniTestFn)(JNIEnv *env);

void jni_test_register(const char *name, JniTestFn fn);
JNI_TEST_NORETURN JNI_TEST_PRINTF(3, 4) void jni_test_fail(const char *file, int line, const char *fmt, ...);

#define JNI_TEST_ASSERT(cond) \
    do { \
        if (!(cond)) { \
            jni_test_fail(__FILE__, __LINE__, "Assertion failed: %s", #cond); \
        } \
    } while (0)

#define JNI_TEST_ASSERT_EQ_INT(expected, actual) \
    do { \
        long long _exp = (long long) (expected); \
        long long _act = (long long) (actual); \
        if (_exp != _act) { \
            jni_test_fail(__FILE__, __LINE__, "Expected %lld, got %lld (%s)", _exp, _act, #actual); \
        } \
    } while (0)

#define JNI_TEST_ASSERT_EQ_SIZE(expected, actual) \
    do { \
        size_t _exp = (size_t) (expected); \
        size_t _act = (size_t) (actual); \
        if (_exp != _act) { \
            jni_test_fail(__FILE__, __LINE__, "Expected %zu, got %zu (%s)", _exp, _act, #actual); \
        } \
    } while (0)

#define JNI_TEST_ASSERT_NOT_NULL(actual) \
    do { \
        if ((actual) == NULL) { \
            jni_test_fail(__FILE__, __LINE__, "Expected %s != NULL", #actual); \
        } \
    } while (0)

#define JNI_TEST_ASSERT_NULL(actual) \
    do { \
        if ((actual) != NULL) { \
            jni_test_fail(__FILE__, __LINE__, "Expected %s == NULL", #actual); \
        } \
    } while (0)

#define JNI_TEST_ASSERT_MEM_EQ(expected, actual, len) \
    do { \
        size_t _len = (size_t) (len); \
        const uint8_t *_exp = (const uint8_t *) (expected); \
        const uint8_t *_act = (const uint8_t *) (actual); \
        if (_len > 0 && (_exp == NULL || _act == NULL)) { \
            jni_test_fail(__FILE__, __LINE__, "NULL buffer in mem compare (len=%zu)", _len); \
        } \
        for (size_t _i = 0; _i < _len; _i++) { \
            if (_exp[_i] != _act[_i]) { \
                jni_test_fail( \
                    __FILE__, __LINE__, \
                    "Memory mismatch at byte %zu/%zu: expected 0x%02X, got 0x%02X", \
                    _i, _len, (unsigned) _exp[_i], (unsigned) _act[_i]); \
            } \
        } \
    } while (0)

void register_jni_string_util_tests(void);

#endif // QJS_KT_JNI_TEST_RUNNER_H
