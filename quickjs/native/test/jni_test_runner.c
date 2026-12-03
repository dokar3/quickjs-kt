#include <setjmp.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>

#include "jni_test_runner.h"

#define MAX_JNI_TESTS 256

typedef struct JniTestCase {
    const char *name;
    JniTestFn fn;
} JniTestCase;

static JniTestCase g_tests[MAX_JNI_TESTS];
static size_t g_test_count = 0;

static jmp_buf g_test_jmp;
static int g_in_test = 0;
static char g_failure_message[1024];

void jni_test_register(const char *name, JniTestFn fn) {
    if (g_test_count >= MAX_JNI_TESTS) {
        fprintf(stderr, "Exceeded MAX_JNI_TESTS (%d)\n", MAX_JNI_TESTS);
        exit(2);
    }
    g_tests[g_test_count].name = name;
    g_tests[g_test_count].fn = fn;
    g_test_count++;
}

void jni_test_fail(const char *file, int line, const char *fmt, ...) {
    int prefix_len = snprintf(g_failure_message, sizeof(g_failure_message), "%s:%d: ", file, line);
    if (prefix_len < 0) {
        prefix_len = 0;
    }
    if ((size_t) prefix_len < sizeof(g_failure_message)) {
        va_list args;
        va_start(args, fmt);
        vsnprintf(
            g_failure_message + prefix_len,
            sizeof(g_failure_message) - (size_t) prefix_len,
            fmt,
            args);
        va_end(args);
    }
    if (g_in_test) {
        longjmp(g_test_jmp, 1);
    }
    fprintf(stderr, "FATAL TEST FAILURE: %s\n", g_failure_message);
    exit(1);
}

static int run_single_test(JNIEnv *env, const JniTestCase *tc) {
    if ((*env)->PushLocalFrame(env, 64) != JNI_OK) {
        snprintf(g_failure_message, sizeof(g_failure_message), "PushLocalFrame failed");
        return 0;
    }
    g_failure_message[0] = '\0';
    g_in_test = 1;
    volatile int passed = 0;
    if (setjmp(g_test_jmp) == 0) {
        tc->fn(env);
        g_in_test = 0;
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
            snprintf(g_failure_message, sizeof(g_failure_message), "Unexpected pending JNI exception");
        } else {
            passed = 1;
        }
    } else {
        g_in_test = 0;
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    }
    (*env)->PopLocalFrame(env, NULL);
    return passed;
}

int main(void) {
    JavaVM *vm = NULL;
    JNIEnv *env = NULL;
    JavaVMInitArgs vm_args;
    vm_args.version = JNI_VERSION_1_8;
    vm_args.nOptions = 0;
    vm_args.options = NULL;
    vm_args.ignoreUnrecognized = JNI_FALSE;

    jint rc = JNI_CreateJavaVM(&vm, (void **) &env, &vm_args);
    if (rc != JNI_OK || vm == NULL || env == NULL) {
        fprintf(stderr, "JNI_CreateJavaVM failed (rc=%d)\n", (int) rc);
        return 1;
    }

    register_jni_string_util_tests();

    size_t passed = 0;
    size_t failed = 0;

    for (size_t i = 0; i < g_test_count; i++) {
        const JniTestCase *tc = &g_tests[i];
        if (run_single_test(env, tc)) {
            passed++;
            printf("[PASS] %s\n", tc->name);
        } else {
            failed++;
            printf("[FAIL] %s\n  %s\n", tc->name, g_failure_message);
        }
    }

    printf("\nSummary: %zu/%zu passed, %zu failed\n", passed, g_test_count, failed);
    (*vm)->DestroyJavaVM(vm);
    return failed == 0 ? 0 : 1;
}
