# Keep JNI entry points; they are called from native code by symbol name.
-keep class com.ygsandbox.secureclient.core.NativeBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# Keep data classes used for JSON serialization across the JNI boundary.
-keep class com.ygsandbox.secureclient.domain.model.** { *; }
