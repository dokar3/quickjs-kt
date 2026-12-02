#include "jni_globals.h"
#include "jni_globals_generated.h"
#include "log_util.h"

static JavaVM *vm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *jvm, void *reserved) {
    (void) reserved;
    __atomic_store_n(&vm, jvm, __ATOMIC_RELEASE);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *jvm, void *reserved) {
    (void) reserved;
    JNIEnv *env = NULL;
    if (jvm != NULL &&
        (*jvm)->GetEnv(jvm, (void **) &env, JNI_VERSION_1_6) == JNI_OK &&
        env != NULL) {
        clear_jni_refs_cache(env);
    }
    __atomic_store_n(&vm, NULL, __ATOMIC_RELEASE);
}

void cache_java_vm(JNIEnv *env) {
    if (__atomic_load_n(&vm, __ATOMIC_ACQUIRE) != NULL) {
        return;
    }
    JavaVM *jvm = NULL;
    if ((*env)->GetJavaVM(env, &jvm) == JNI_OK && jvm != NULL) {
        __atomic_store_n(&vm, jvm, __ATOMIC_RELEASE);
    }
}

JNIEnv *get_jni_env() {
    JavaVM *jvm = __atomic_load_n(&vm, __ATOMIC_ACQUIRE);
    if (jvm == NULL) {
        log("Cannot get jni env because the vm is not cached.");
        return NULL;
    }
    JNIEnv *env = NULL;
    int attached = 0;
    jint get_env_result = (*jvm)->GetEnv(jvm, (void **) &env, JNI_VERSION_1_6);
    if (get_env_result == JNI_OK) {
        attached = 1;
    } else if (get_env_result == JNI_EDETACHED) {
        // Got a warning on Android Studio when casting &env to (void **)
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wincompatible-pointer-types"
        if ((*jvm)->AttachCurrentThread(jvm, (void **) &env, NULL) == JNI_OK) {
#pragma clang diagnostic pop
            attached = 1;
        } else {
            log("Failed to attach current thread.");
        }
    } else if (get_env_result == JNI_EVERSION) {
        log("Unsupported JNI version.");
    }
    if (attached == 0) {
        return NULL;
    }
    return env;
}
