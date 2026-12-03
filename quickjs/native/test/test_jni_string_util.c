#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "jni_string_util.h"
#include "jni_test_runner.h"

/* Helpers */

static void assert_utf16_eq(JNIEnv *env, const jchar *expected, jsize expected_len, jstring actual) {
    JNI_TEST_ASSERT_NOT_NULL(actual);
    JNI_TEST_ASSERT_EQ_INT(JNI_FALSE, (*env)->ExceptionCheck(env));

    jsize actual_len = (*env)->GetStringLength(env, actual);
    JNI_TEST_ASSERT_EQ_INT(expected_len, actual_len);
    if (expected_len > 0) {
        jchar *buf = (jchar *) malloc((size_t) expected_len * sizeof(jchar));
        JNI_TEST_ASSERT_NOT_NULL(buf);
        (*env)->GetStringRegion(env, actual, 0, expected_len, buf);
        JNI_TEST_ASSERT_EQ_INT(JNI_FALSE, (*env)->ExceptionCheck(env));
        JNI_TEST_ASSERT_MEM_EQ(expected, buf, (size_t) expected_len * sizeof(jchar));
        free(buf);
    }
}

static void assert_utf8_roundtrip(JNIEnv *env, const char *utf8, size_t len, jsize expected_utf16_len) {
    jstring jstr = jni_string_from_utf8(env, utf8, len);
    JNI_TEST_ASSERT_NOT_NULL(jstr);
    JNI_TEST_ASSERT_EQ_INT(JNI_FALSE, (*env)->ExceptionCheck(env));
    JNI_TEST_ASSERT_EQ_INT(expected_utf16_len, (*env)->GetStringLength(env, jstr));

    JniUtf8String out = {(char *) (uintptr_t) 0x1, 999};
    JNI_TEST_ASSERT_EQ_INT(1, jni_string_to_utf8(env, jstr, &out));
    JNI_TEST_ASSERT_NOT_NULL(out.data);
    JNI_TEST_ASSERT_EQ_SIZE(len, out.length);
    if (len > 0) {
        JNI_TEST_ASSERT_MEM_EQ(utf8, out.data, len);
    }
    JNI_TEST_ASSERT_EQ_INT('\0', out.data[out.length]);

    jni_utf8_string_release(&out);
    JNI_TEST_ASSERT_NULL(out.data);
    JNI_TEST_ASSERT_EQ_SIZE(0, out.length);
    (*env)->DeleteLocalRef(env, jstr);
}

static void assert_utf16_roundtrip(JNIEnv *env, const jchar *utf16, jsize len) {
    jstring jstr = (*env)->NewString(env, utf16, len);
    JNI_TEST_ASSERT_NOT_NULL(jstr);

    JniUtf8String out;
    JNI_TEST_ASSERT_EQ_INT(1, jni_string_to_utf8(env, jstr, &out));
    JNI_TEST_ASSERT_NOT_NULL(out.data);
    JNI_TEST_ASSERT_EQ_INT('\0', out.data[out.length]);

    jstring back = jni_string_from_utf8(env, out.data, out.length);
    assert_utf16_eq(env, utf16, len, back);

    jni_utf8_string_release(&out);
    (*env)->DeleteLocalRef(env, back);
    (*env)->DeleteLocalRef(env, jstr);
}

static void assert_decodes_to_utf16(
        JNIEnv *env,
        const uint8_t *bytes,
        size_t len,
        const jchar *expected,
        jsize expected_len) {
    jstring s = jni_string_from_utf8(env, (const char *) bytes, len);
    assert_utf16_eq(env, expected, expected_len, s);
    (*env)->DeleteLocalRef(env, s);
}

/* Tests */

static void test_null_and_release(JNIEnv *env) {
    jstring sample = (*env)->NewStringUTF(env, "hello");
    JNI_TEST_ASSERT_NOT_NULL(sample);

    JNI_TEST_ASSERT_EQ_INT(0, jni_string_to_utf8(env, sample, NULL));

    JniUtf8String res = {(char *) (uintptr_t) 0x1, 42};
    JNI_TEST_ASSERT_EQ_INT(0, jni_string_to_utf8(env, NULL, &res));
    JNI_TEST_ASSERT_NULL(res.data);
    JNI_TEST_ASSERT_EQ_SIZE(0, res.length);

    /* Release is NULL-safe and idempotent */
    jni_utf8_string_release(NULL);
    jni_utf8_string_release(&res);

    JNI_TEST_ASSERT_EQ_INT(1, jni_string_to_utf8(env, sample, &res));
    JNI_TEST_ASSERT_NOT_NULL(res.data);
    jni_utf8_string_release(&res);
    JNI_TEST_ASSERT_NULL(res.data);
    JNI_TEST_ASSERT_EQ_SIZE(0, res.length);
    jni_utf8_string_release(&res);

    JNI_TEST_ASSERT_NULL(jni_string_from_utf8(env, NULL, 0));
    JNI_TEST_ASSERT_NULL(jni_string_from_utf8(env, NULL, 10));
    JNI_TEST_ASSERT_NULL(jni_string_from_utf8_c_string(env, NULL));
}

static void test_empty_string(JNIEnv *env) {
    assert_utf8_roundtrip(env, "", 0, 0);

    jstring from_cstr = jni_string_from_utf8_c_string(env, "");
    JNI_TEST_ASSERT_NOT_NULL(from_cstr);
    JNI_TEST_ASSERT_EQ_INT(0, (*env)->GetStringLength(env, from_cstr));
}

static void test_unicode_roundtrips(JNIEnv *env) {
    /* 1-byte ASCII */
    const char *ascii = "Hello, QuickJS-kt! 0123456789 _-./:@~";
    assert_utf8_roundtrip(env, ascii, strlen(ascii), (jsize) strlen(ascii));

    /* 2-byte Latin, 3-byte CJK, 4-byte emoji (2 UTF-16 code units per emoji) */
    const char *latin = "café naïve résumé";
    assert_utf8_roundtrip(env, latin, strlen(latin), 17);

    const char *cjk = "中文测试日本語한글";
    assert_utf8_roundtrip(env, cjk, strlen(cjk), 9);

    const char *emoji = "😀🚀🎉𐐀";
    assert_utf8_roundtrip(env, emoji, strlen(emoji), 8);

    const char *mixed = "ASCII 中文 café 😀 👩‍💻";
    assert_utf8_roundtrip(env, mixed, strlen(mixed), 22);

    /* NUL-terminated C-string helper matches length-delimited helper */
    jstring from_cstr = jni_string_from_utf8_c_string(env, mixed);
    JniUtf8String out;
    JNI_TEST_ASSERT_EQ_INT(1, jni_string_to_utf8(env, from_cstr, &out));
    JNI_TEST_ASSERT_EQ_SIZE(strlen(mixed), out.length);
    JNI_TEST_ASSERT_MEM_EQ(mixed, out.data, out.length);
    jni_utf8_string_release(&out);

    /* Plane & encoding boundaries: U+0000, U+007F, U+0080, U+07FF, U+0800, U+FFFF, U+10000, U+10FFFF */
    const jchar boundaries[] = {
        0x0000, 0x007F,
        0x0080, 0x07FF,
        0x0800, 0xD7FF, 0xE000, 0xFFFD, 0xFFFF,
        0xD800, 0xDC00,
        0xDBFF, 0xDFFF
    };
    assert_utf16_roundtrip(env, boundaries, (jsize) (sizeof(boundaries) / sizeof(boundaries[0])));
}

static void test_embedded_nul(JNIEnv *env) {
    const char text[] = "\0before\0中文\0😀\0after\0";
    const size_t len = sizeof(text) - 1;
    /* 1 + 6 + 1 + 2 + 1 + 2 + 1 + 5 + 1 = 20 UTF-16 code units */
    assert_utf8_roundtrip(env, text, len, 20);

    /* C-string variant stops at first NUL */
    const char cstr[] = "ab\0cd";
    jstring truncated = jni_string_from_utf8_c_string(env, cstr);
    const jchar expected_ab[] = {'a', 'b'};
    assert_utf16_eq(env, expected_ab, 2, truncated);
}

static void test_unpaired_surrogates(JNIEnv *env) {
    /* Lone high, lone low, reversed pair, and high before a valid surrogate pair */
    const jchar high[] = {0xD83D};
    const jchar low[] = {0xDE00};
    const jchar reversed[] = {0xDE00, 0xD83D};
    const jchar mixed[] = {0xD800, 0xD83D, 0xDE00, '!', 0xDBFF};

    assert_utf16_roundtrip(env, high, 1);
    assert_utf16_roundtrip(env, low, 1);
    assert_utf16_roundtrip(env, reversed, 2);
    assert_utf16_roundtrip(env, mixed, 5);
}

static void test_invalid_utf8_replaced(JNIEnv *env) {
    /* Invalid leads & lone continuations */
    {
        const uint8_t bad[] = {0x80, 0xBF, 0xC0, 0xC1, 0xF5, 0xFE, 0xFF};
        const jchar exp[] = {0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD};
        assert_decodes_to_utf16(env, bad, sizeof(bad), exp, 7);
    }

    /* Overlong 2-, 3-, and 4-byte sequences */
    {
        const uint8_t o2[] = {0xC0, 0xAF};
        const uint8_t o3[] = {0xE0, 0x9F, 0xBF};
        const uint8_t o4[] = {0xF0, 0x8F, 0xBF, 0xBF};
        const jchar fffd4[] = {0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD};
        assert_decodes_to_utf16(env, o2, sizeof(o2), fffd4, 2);
        assert_decodes_to_utf16(env, o3, sizeof(o3), fffd4, 3);
        assert_decodes_to_utf16(env, o4, sizeof(o4), fffd4, 4);
    }

    /* Above U+10FFFF and truncated sequences */
    {
        const uint8_t above[] = {0xF4, 0x90, 0x80, 0x80};
        const uint8_t trunc2[] = {0xC2};
        const uint8_t trunc3[] = {0xE2, 0x82};
        const uint8_t trunc4[] = {0xF0, 0x9F, 0x98};
        const jchar fffd4[] = {0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD};
        assert_decodes_to_utf16(env, above, sizeof(above), fffd4, 4);
        assert_decodes_to_utf16(env, trunc2, sizeof(trunc2), fffd4, 1);
        assert_decodes_to_utf16(env, trunc3, sizeof(trunc3), fffd4, 2);
        assert_decodes_to_utf16(env, trunc4, sizeof(trunc4), fffd4, 3);
    }

    /* Recovery before valid ASCII and valid multibyte UTF-8 */
    {
        const uint8_t mixed[] = {
            'A', 0xC2, 'B', 0xE0, 0xA0, 'C', 0xF0, 0x90, 0x80, 'D', 0xFF, 0xE4, 0xB8, 0xAD
        };
        const jchar exp[] = {
            'A', 0xFFFD, 'B', 0xFFFD, 0xFFFD, 'C', 0xFFFD, 0xFFFD, 0xFFFD, 'D', 0xFFFD, 0x4E2D
        };
        assert_decodes_to_utf16(env, mixed, sizeof(mixed), exp, 12);
    }
}

static void test_varying_lengths_and_transitions(JNIEnv *env) {
    /* Round-trip ASCII and mixed Unicode across short, medium, and large lengths */
    static const jsize lengths[] = {1, 7, 16, 33, 128, 513, 1025, 5000, 65536};
    for (size_t k = 0; k < sizeof(lengths) / sizeof(lengths[0]); k++) {
        jsize len = lengths[k];
        jchar *ascii = (jchar *) malloc((size_t) len * sizeof(jchar));
        jchar *mixed = (jchar *) malloc((size_t) len * sizeof(jchar));
        JNI_TEST_ASSERT_NOT_NULL(ascii);
        JNI_TEST_ASSERT_NOT_NULL(mixed);

        for (jsize i = 0; i < len; i++) {
            ascii[i] = (jchar) (0x20 + (i % 95));
        }

        jsize idx = 0;
        uint32_t seq = 0;
        while (idx < len) {
            switch (seq++ % 5) {
                case 0:
                    mixed[idx++] = (jchar) ('a' + (seq % 26));
                    break;
                case 1:
                    mixed[idx++] = (jchar) (0x00C0 + (seq % 60));
                    break;
                case 2:
                    mixed[idx++] = (jchar) (0x4E00 + (seq % 256));
                    break;
                case 3:
                    if (idx + 1 < len) {
                        uint32_t cp = (0x1F600 + (seq & 0x3F)) - 0x10000;
                        mixed[idx++] = (jchar) (0xD800 + (cp >> 10));
                        mixed[idx++] = (jchar) (0xDC00 + (cp & 0x3FF));
                        break;
                    }
                    /* fall through */
                default:
                    mixed[idx++] = (seq & 1) ? 0xD83D : 0xDE00;
                    break;
            }
        }

        assert_utf16_roundtrip(env, ascii, len);
        assert_utf16_roundtrip(env, mixed, len);
        free(ascii);
        free(mixed);
    }

    /* Long strings whose character distribution shifts mid-string (ASCII -> CJK, Latin -> CJK, CJK -> ASCII) */
    const jsize n = 6000;
    jchar *buf = (jchar *) malloc((size_t) n * sizeof(jchar));
    JNI_TEST_ASSERT_NOT_NULL(buf);

    for (jsize i = 0; i < n; i++) {
        buf[i] = (i < 1000) ? (jchar) ('a' + (i % 26)) : (jchar) (0x4E00 + (i % 256));
    }
    assert_utf16_roundtrip(env, buf, n);

    for (jsize i = 0; i < n; i++) {
        buf[i] = (i < 1000) ? (jchar) (0x0080 + (i % 64)) : (jchar) (0x4E00 + (i % 256));
    }
    assert_utf16_roundtrip(env, buf, n);

    for (jsize i = 0; i < n; i++) {
        buf[i] = (i < 1000) ? (jchar) (0x4E00 + (i % 256)) : (jchar) ('A' + (i % 26));
    }
    assert_utf16_roundtrip(env, buf, n);

    /* Non-ASCII character placed at every alignment within an ASCII string */
    static const jchar non_ascii[] = {0x0080, 0x0100, 0x4E2D, 0x8000, 0xD83D};
    for (size_t p = 0; p < sizeof(non_ascii) / sizeof(non_ascii[0]); p++) {
        for (jsize pos = 0; pos < 32; pos++) {
            jchar s[64];
            for (jsize i = 0; i < 64; i++) {
                s[i] = (jchar) ('a' + (i % 26));
            }
            s[pos] = non_ascii[p];
            assert_utf16_roundtrip(env, s, 64);
        }
    }

    free(buf);
}

static void test_length_overflow_throws_oom(JNIEnv *env) {
    if (SIZE_MAX <= (size_t) INT_MAX) {
        return;
    }

    jclass oom_cls = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
    jclass ise_cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    JNI_TEST_ASSERT_NOT_NULL(oom_cls);
    JNI_TEST_ASSERT_NOT_NULL(ise_cls);

    size_t huge = (size_t) INT_MAX + 1;
    JNI_TEST_ASSERT_NULL(jni_string_from_utf8(env, "x", huge));
    jthrowable thrown = (*env)->ExceptionOccurred(env);
    JNI_TEST_ASSERT_NOT_NULL(thrown);
    (*env)->ExceptionClear(env);
    JNI_TEST_ASSERT((*env)->IsInstanceOf(env, thrown, oom_cls));
    (*env)->DeleteLocalRef(env, thrown);

    /* Must not overwrite an already-pending exception */
    (*env)->ThrowNew(env, ise_cls, "existing");
    JNI_TEST_ASSERT_NULL(jni_string_from_utf8(env, "x", huge));
    jthrowable preserved = (*env)->ExceptionOccurred(env);
    JNI_TEST_ASSERT_NOT_NULL(preserved);
    (*env)->ExceptionClear(env);
    JNI_TEST_ASSERT((*env)->IsInstanceOf(env, preserved, ise_cls));
    (*env)->DeleteLocalRef(env, preserved);
}

void register_jni_string_util_tests(void) {
    jni_test_register("jni_string_util/null_and_release", test_null_and_release);
    jni_test_register("jni_string_util/empty_string", test_empty_string);
    jni_test_register("jni_string_util/unicode_roundtrips", test_unicode_roundtrips);
    jni_test_register("jni_string_util/embedded_nul", test_embedded_nul);
    jni_test_register("jni_string_util/unpaired_surrogates", test_unpaired_surrogates);
    jni_test_register("jni_string_util/invalid_utf8_replaced", test_invalid_utf8_replaced);
    jni_test_register("jni_string_util/varying_lengths_and_transitions", test_varying_lengths_and_transitions);
    jni_test_register("jni_string_util/length_overflow_throws_oom", test_length_overflow_throws_oom);
}
