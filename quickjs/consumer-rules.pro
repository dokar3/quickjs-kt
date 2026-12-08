# Everything the native library (quickjs/native/jni) looks up by name must be kept here: R8
# cannot see those uses.
-keep,allowoptimization class com.dokar.quickjs.QuickJs { *; }
-keep,allowoptimization class com.dokar.quickjs.QuickJsException { *; }
# Constructed only by the native side of QuickJs.memoryUsage.
-keep,allowoptimization class com.dokar.quickjs.MemoryUsage { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsProperty { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsFunction { *; }
-keep,allowoptimization class com.dokar.quickjs.binding.JsObject { *; }
# The native side reads the field 'storage' and calls the constructor (byte[]).
-keep,allowoptimization class kotlin.UByteArray { *; }
