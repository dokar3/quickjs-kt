#ifndef QUICKJS_NATIVE_OPERATIONS_H
#define QUICKJS_NATIVE_OPERATIONS_H

#if defined(_WIN32)
#define QUICKJS_NATIVE_OPERATIONS_API __declspec(dllexport)
#else
#define QUICKJS_NATIVE_OPERATIONS_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

QUICKJS_NATIVE_OPERATIONS_API void quickjs_native_operations_install(
        void *context,
        void *runtime);

QUICKJS_NATIVE_OPERATIONS_API int quickjs_native_operations_execute(
        void *context,
        void *runtime);

QUICKJS_NATIVE_OPERATIONS_API void quickjs_native_operations_uninstall(
        void *context,
        void *runtime);

QUICKJS_NATIVE_OPERATIONS_API int quickjs_native_operations_cleanup_count(void);

QUICKJS_NATIVE_OPERATIONS_API void quickjs_native_operations_reset_cleanup_count(void);

/* Stores a marker of the binding in the runtime opaque slot. */
QUICKJS_NATIVE_OPERATIONS_API void quickjs_native_operations_set_runtime_opaque(void *runtime_pointer);

/* 1 if the runtime opaque slot still holds the unchanged marker. */
QUICKJS_NATIVE_OPERATIONS_API int quickjs_native_operations_runtime_opaque_intact(void *runtime_pointer);

#ifdef __cplusplus
}
#endif

#endif
