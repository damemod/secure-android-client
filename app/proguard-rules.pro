# Keep JNI entry points; they are called from native code by symbol name.
-keep class com.ygsandbox.secureclient.core.NativeBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# Keep data classes used for JSON serialization across the JNI boundary.
-keep class com.ygsandbox.secureclient.domain.model.** { *; }
# Reply payloads nested in NativeBridge are deserialized reflectively via
# serializer<T>(); keep them and their companion/serializer in release builds.
-keep class com.ygsandbox.secureclient.core.NativeBridge$** { *; }
-keep class kotlinx.serialization.json.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses
