// Script to generate JNI class/method/field cache
import * as fs from "fs";
import * as path from "path";
import { promisify } from "util";

const HEADER_DEFINE = "QJS_KT_JNI_GLOBALS_GENERATED_H";

const WRITE_PATH = "quickjs/native/jni";
const FILE_BASE_NAME = "jni_globals_generated";

const JNI_REFS = [
  {
    className: "kotlin/Unit",
    methods: [],
    requireSetter: true,
  },
  {
    className: "kotlin/UByteArray",
    methods: [{ name: "<init>", sign: "([B)V" }],
    fields: [{ name: "storage", type: "[B" }],
    requireSetter: true,
  },
  {
    className: "java/lang/Short",
    methods: [
      { name: "shortValue", sign: "()S" },
    ],
  },
  {
    className: "java/lang/Byte",
    methods: [
      { name: "byteValue", sign: "()B" },
    ],
  },
  {
    className: "java/lang/Integer",
    methods: [
      { name: "valueOf", sign: "(I)Ljava/lang/Integer;", isStatic: true },
      { name: "intValue", sign: "()I" },
    ],
  },
  {
    className: "java/lang/Long",
    methods: [
      { name: "valueOf", sign: "(J)Ljava/lang/Long;", isStatic: true },
      { name: "longValue", sign: "()J" },
    ],
  },
  {
    className: "java/lang/Float",
    methods: [{ name: "floatValue", sign: "()F" }],
  },
  {
    className: "java/lang/Double",
    methods: [
      { name: "valueOf", sign: "(D)Ljava/lang/Double;", isStatic: true },
      { name: "doubleValue", sign: "()D" },
    ],
    fields: [{ name: "NaN", type: "D", isStatic: true }],
  },
  {
    className: "java/lang/Boolean",
    methods: [
      { name: "valueOf", sign: "(Z)Ljava/lang/Boolean;", isStatic: true },
      { name: "booleanValue", sign: "()Z" },
    ],
  },
  {
    className: "java/lang/String",
    methods: [],
  },
  {
    className: "java/lang/Object",
    methods: [{ name: "toString", sign: "()Ljava/lang/String;" }],
  },
  {
    className: "java/lang/System",
    methods: [
      {
        name: "identityHashCode",
        sign: "(Ljava/lang/Object;)I",
        isStatic: true,
      },
    ],
  },
  {
    className: "java/lang/Class",
    methods: [
      { name: "getName", sign: "()Ljava/lang/String;" },
      { name: "isArray", sign: "()Z" },
    ],
  },
  {
    className: "java/lang/Throwable",
    methods: [
      { name: "getMessage", sign: "()Ljava/lang/String;" },
      { name: "getStackTrace", sign: "()[Ljava/lang/StackTraceElement;" },
    ],
  },
  {
    className: "java/util/Set",
    methods: [
      { name: "iterator", sign: "()Ljava/util/Iterator;" },
      { name: "add", sign: "(Ljava/lang/Object;)Z" },
      { name: "contains", sign: "(Ljava/lang/Object;)Z" },
      { name: "isEmpty", sign: "()Z" },
    ],
  },
  {
    className: "java/util/Iterator",
    methods: [
      { name: "hasNext", sign: "()Z" },
      { name: "next", sign: "()Ljava/lang/Object;" },
    ],
  },
  {
    className: "java/util/List",
    methods: [
      { name: "size", sign: "()I" },
      { name: "get", sign: "(I)Ljava/lang/Object;" },
      { name: "add", sign: "(Ljava/lang/Object;)Z" }
    ],
  },
  {
    className: "java/util/ArrayList",
    methods: [
      { name: "<init>", sign: "()V" },
      { name: "<init>", alias: "init_with_capacity", sign: "(I)V" },
    ],
  },
  {
    className: "java/util/Map",
    methods: [{ name: "entrySet", sign: "()Ljava/util/Set;" }],
  },
  {
    className: "java/util/Map$Entry",
    methods: [
      { name: "getKey", sign: "()Ljava/lang/Object;" },
      { name: "getValue", sign: "()Ljava/lang/Object;" },
    ],
  },
  {
    className: "java/util/HashSet",
    methods: [{ name: "<init>", sign: "()V" }],
  },
  {
    className: "java/util/LinkedHashMap",
    methods: [
      { name: "<init>", sign: "()V" },
      {
        name: "put",
        sign: "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
      },
    ],
  },
  {
    className: "java/util/LinkedHashSet",
    methods: [
      { name: "<init>", sign: "()V" },
      {
        name: "add",
        sign: "(Ljava/lang/Object;)Z",
      },
    ],
  },
  {
    className: "com/dokar/quickjs/QuickJsException",
    methods: [
      { name: "<init>", sign: "(Ljava/lang/String;)V" },
      {
        name: "<init>",
        alias: "init_with_stack",
        sign: "(Ljava/lang/String;Ljava/lang/String;)V",
      },
    ],
  },
  {
    className: "com/dokar/quickjs/QuickJs",
    methods: [
      {
        name: "onCallGetter",
        sign: "(JLjava/lang/String;)Ljava/lang/Object;",
      },
      {
        name: "onCallSetter",
        sign: "(JLjava/lang/String;Ljava/lang/Object;)V",
      },
      {
        name: "onCallFunction",
        sign: "(JLjava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;",
      },
      {
        name: "setEvalException",
        sign: "(Ljava/lang/Throwable;)V",
      },
      {
        name: "setUnhandledPromiseRejection",
        sign: "(JLjava/lang/Object;)V",
      },
      {
        name: "clearHandledPromiseRejection",
        sign: "(J)V",
      },
    ],
  },
  {
    className: "com/dokar/quickjs/MemoryUsage",
    methods: [{ name: "<init>", sign: "(JJJJJJJJJJJJJJJJJJJJJJJJJJ)V" }],
  },
  {
    className: "com/dokar/quickjs/binding/JsProperty",
    fields: [
      { name: "name", type: "Ljava/lang/String;" },
      { name: "configurable", type: "Z" },
      { name: "writable", type: "Z" },
      { name: "enumerable", type: "Z" },
    ],
  },
  {
    className: "com/dokar/quickjs/binding/JsFunction",
    fields: [
      { name: "name", type: "Ljava/lang/String;" },
      { name: "isAsync", type: "Z" },
    ],
  },
  {
    className: "com/dokar/quickjs/binding/JsObject",
    methods: [{ name: "<init>", sign: "(Ljava/util/Map;)V" }],
  },
];

/**
 * @param {string} text Camel case class name or method name or field name.
 */
function camelCaseSnackCase(text) {
  const parts = text.split("/");
  // Ignore package name
  let result = parts[parts.length - 1];

  // Remove $
  result = result.replace(/[\$<>]/g, "");

  // Insert _ between words
  // Match '[A]bb[C]DD'
  result = result.replace(/(?<![A-Z])[A-Z](?![A-Z])/g, (match) => {
    return "_" + match.toLowerCase();
  });

  // Remove leading _
  if (result.startsWith("_")) {
    result = result.substring(1);
  }

  return result.toLowerCase();
}

/**
 * @param {string} jniName
 * @returns {string}
 */
function srcClassName(jniName) {
  return "cls_" + camelCaseSnackCase(jniName);
}

/**
 * @param {string} jniClassName
 * @param {string} jniName
 * @param {string} alias Optional alias for the method
 * @returns {string}
 */
function srcMethodName(jniClassName, jniName, alias) {
  return (
    "method_" +
    camelCaseSnackCase(jniClassName) +
    "_" +
    camelCaseSnackCase(alias != null ? alias : jniName)
  );
}

/**
 * @param {string} jniClassName
 * @param {string} jniName
 * @returns {string}
 */
function srcFieldName(jniClassName, jniName) {
  return (
    "field_" +
    camelCaseSnackCase(jniClassName) +
    "_" +
    camelCaseSnackCase(jniName)
  );
}

/**
 * @returns {string}
 */
function generateHeader() {
  const classDefinitions = JNI_REFS.reduce((acc, item) => {
    const { className, requireSetter } = item;
    const name = srcClassName(className);
    const defs = [`jclass ${name}(JNIEnv *env);`];
    if (requireSetter === true) {
      defs.push(`int has_${name}(void);`);
      defs.push(`void set_${name}(JNIEnv *env, jclass cls);`);
    }
    return acc.concat(defs);
  }, []);

  const methodDefinitions = JNI_REFS.reduce((acc, item) => {
    const { className, methods } = item;
    if (methods == null) {
      return acc;
    }
    return acc.concat(
      methods.map((method) => {
        const name = srcMethodName(className, method.name, method.alias);
        return `jmethodID ${name}(JNIEnv *env);`;
      })
    );
  }, []);

  const fieldDefinitions = JNI_REFS.reduce((acc, item) => {
    const { className, fields } = item;
    if (fields == null) {
      return acc;
    }
    return acc.concat(
      fields.map((field) => {
        const name = srcFieldName(className, field.name);
        return `jfieldID ${name}(JNIEnv *env);`;
      })
    );
  }, []);

  const code = `/// Generated header file
#ifndef ${HEADER_DEFINE}
#define ${HEADER_DEFINE}

#include <jni.h>

${classDefinitions.join("\n\n")}

${methodDefinitions.join("\n\n")}

${fieldDefinitions.join("\n\n")}

void clear_jni_refs_cache(JNIEnv *env);

#endif // ${HEADER_DEFINE}
`;

  return code;
}

/**
 * @returns {string}
 */
function generateSource() {
  const classDeclarations = JNI_REFS.reduce((acc, item) => {
    const { className } = item;
    const name = srcClassName(className);
    return acc.concat([`static jclass _${name} = NULL;`]);
  }, []);

  const classBodies = JNI_REFS.reduce((acc, item) => {
    const { className, requireSetter } = item;
    const name = srcClassName(className);

    if (requireSetter === true) {
      return acc.concat([
        `int has_${name}(void) {
    return __atomic_load_n(&_${name}, __ATOMIC_ACQUIRE) != NULL;
}`,
        `jclass ${name}(JNIEnv *env) {
    jclass cached = __atomic_load_n(&_${name}, __ATOMIC_ACQUIRE);
    if (cached == NULL) {
        jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (cls != NULL) {
            (*env)->ThrowNew(env, cls, "Global class reference for '${className}' is not initialized. Ensure set_${name} is called.");
            (*env)->DeleteLocalRef(env, cls);
        }
        return NULL;
    }
    return cached;
}`,
      ]);
    } else {
      return acc.concat([
        `jclass ${name}(JNIEnv *env) {
    return get_or_cache_class(env, &_${name}, "${className}");
}`,
      ]);
    }
  }, []);

  const classClearStatements = JNI_REFS.reduce((acc, item) => {
    const { className } = item;
    const name = srcClassName(className);
    return acc.concat([`delete_cached_class(env, &_${name});`]);
  }, []);

  const methodDeclarations = JNI_REFS.reduce((acc, item) => {
    const { className, methods } = item;
    if (methods == null) {
      return acc;
    }
    return acc.concat(
      methods.map((method) => {
        const name = srcMethodName(className, method.name, method.alias);
        return `static jmethodID _${name} = NULL;`;
      })
    );
  }, []);

  const methodClearStatements = JNI_REFS.reduce((acc, item) => {
    const { className, methods } = item;
    if (methods == null) {
      return acc;
    }
    return acc.concat(
      methods.map((method) => {
        const name = srcMethodName(className, method.name, method.alias);
        return `__atomic_store_n(&_${name}, NULL, __ATOMIC_RELEASE);`;
      })
    );
  }, []);

  const methodBodies = JNI_REFS.reduce((acc, item) => {
    const { className, methods } = item;
    if (methods == null) {
      return acc;
    }
    const classFunName = srcClassName(className);
    return acc.concat(
      methods.map((method) => {
        const name = srcMethodName(className, method.name, method.alias);
        const isStatic = method.isStatic === true ? 1 : 0;
        return `jmethodID ${name}(JNIEnv *env) {
    return get_or_cache_method(env, &_${name}, ${classFunName}, "${method.name}", "${method.sign}", ${isStatic});
}`;
      })
    );
  }, []);

  const classSetters = JNI_REFS.reduce((acc, item) => {
    const { className, requireSetter } = item;
    if (requireSetter !== true) {
      return acc;
    }
    const name = srcClassName(className);
    return acc.concat([
      `void set_${name}(JNIEnv *env, jclass cls) {
    cache_provided_class(env, &_${name}, cls);
}`,
    ]);
  }, []);

  const fieldDeclarations = JNI_REFS.reduce((acc, item) => {
    const { className, fields } = item;
    if (fields == null) {
      return acc;
    }
    return acc.concat(
      fields.map((field) => {
        const name = srcFieldName(className, field.name);
        return `static jfieldID _${name} = NULL;`;
      })
    );
  }, []);

  const fieldClearStatements = JNI_REFS.reduce((acc, item) => {
    const { className, fields } = item;
    if (fields == null) {
      return acc;
    }
    return acc.concat(
      fields.map((field) => {
        const name = srcFieldName(className, field.name);
        return `__atomic_store_n(&_${name}, NULL, __ATOMIC_RELEASE);`;
      })
    );
  }, []);

  const fieldBodies = JNI_REFS.reduce((acc, item) => {
    const { className, fields } = item;
    if (fields == null) {
      return acc;
    }
    const classFunName = srcClassName(className);
    return acc.concat(
      fields.map((field) => {
        const name = srcFieldName(className, field.name);
        const isStatic = field.isStatic === true ? 1 : 0;
        return `jfieldID ${name}(JNIEnv *env) {
    return get_or_cache_field(env, &_${name}, ${classFunName}, "${field.name}", "${field.type}", ${isStatic});
}`;
      })
    );
  }, []);

  const code = `/// Generated source file
#include "${FILE_BASE_NAME}.h"

// Cached classes
${classDeclarations.join("\n")}

// Cached methods
${methodDeclarations.join("\n")}

// Cached fields
${fieldDeclarations.join("\n")}

static jclass get_or_cache_class(JNIEnv *env, jclass *slot, const char *name) {
    jclass cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass local = (*env)->FindClass(env, name);
    if (local == NULL) {
        return NULL;
    }
    jclass global_cls = (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (global_cls == NULL) {
        return NULL;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(
            slot, &expected, global_cls, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        (*env)->DeleteGlobalRef(env, global_cls);
        return expected;
    }
    return global_cls;
}

static void cache_provided_class(JNIEnv *env, jclass *slot, jclass cls) {
    if (cls == NULL || __atomic_load_n(slot, __ATOMIC_ACQUIRE) != NULL) {
        return;
    }
    jclass global_cls = (*env)->NewGlobalRef(env, cls);
    if (global_cls == NULL) {
        return;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(
            slot, &expected, global_cls, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        (*env)->DeleteGlobalRef(env, global_cls);
    }
}

static jmethodID get_or_cache_method(JNIEnv *env,
                                     jmethodID *slot,
                                     jclass (*get_cls)(JNIEnv *),
                                     const char *name,
                                     const char *sig,
                                     int is_static) {
    jmethodID cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass cls = get_cls(env);
    if (cls == NULL) {
        return NULL;
    }
    jmethodID id = is_static
            ? (*env)->GetStaticMethodID(env, cls, name, sig)
            : (*env)->GetMethodID(env, cls, name, sig);
    if (id != NULL) {
        __atomic_store_n(slot, id, __ATOMIC_RELEASE);
    }
    return id;
}

static jfieldID get_or_cache_field(JNIEnv *env,
                                   jfieldID *slot,
                                   jclass (*get_cls)(JNIEnv *),
                                   const char *name,
                                   const char *sig,
                                   int is_static) {
    jfieldID cached = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (cached != NULL) {
        return cached;
    }
    jclass cls = get_cls(env);
    if (cls == NULL) {
        return NULL;
    }
    jfieldID id = is_static
            ? (*env)->GetStaticFieldID(env, cls, name, sig)
            : (*env)->GetFieldID(env, cls, name, sig);
    if (id != NULL) {
        __atomic_store_n(slot, id, __ATOMIC_RELEASE);
    }
    return id;
}

static void delete_cached_class(JNIEnv *env, jclass *slot) {
    jclass ref = __atomic_exchange_n(slot, NULL, __ATOMIC_ACQ_REL);
    if (ref != NULL) {
        (*env)->DeleteGlobalRef(env, ref);
    }
}

${classBodies.join("\n\n")}

${classSetters.join("\n\n")}

${methodBodies.join("\n\n")}

${fieldBodies.join("\n\n")}

void clear_jni_refs_cache(JNIEnv *env) {
${classClearStatements.map((item) => "    " + item).join("\n")}

${methodClearStatements.map((item) => "    " + item).join("\n")}

${fieldClearStatements.map((item) => "    " + item).join("\n")}
}
`;

  return code;
}

const headerFile = path.join(process.cwd(), WRITE_PATH, FILE_BASE_NAME + ".h");
const sourceFile = path.join(process.cwd(), WRITE_PATH, FILE_BASE_NAME + ".c");

await promisify(fs.writeFile)(headerFile, generateHeader());
await promisify(fs.writeFile)(sourceFile, generateSource());
