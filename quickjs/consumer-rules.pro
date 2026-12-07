# Everything the native library (quickjs/native/jni) looks up by name has to be listed here: R8
# cannot see those uses. A class or member that is missing works in a debug build and aborts the
# app in a minified one (JNI: "mid == null in call to NewObject").
-keep,allowoptimization class com.dokar.quickjs.QuickJs { *; }
-keep,allowoptimization class com.dokar.quickjs.QuickJsException { *; }
# Built by the native side of QuickJs.memoryUsage through a constructor no Kotlin code calls.
-keep,allowoptimization class com.dokar.quickjs.MemoryUsage { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsProperty { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsFunction { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsObject { *; }
# The native side reads the field 'storage' and calls the constructor (byte[]).
-keep,allowoptimization class kotlin.UByteArray { *; }
