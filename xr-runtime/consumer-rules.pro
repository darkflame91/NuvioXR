# Native methods and their JNI callbacks are looked up by name.
-keepclasseswithmembernames class com.nuvio.xr.runtime.** {
    native <methods>;
}
-keepclassmembers class com.nuvio.xr.runtime.XrImmersiveSession {
    void onNativeStateChanged(int);
    void onNativeSessionEnded(int, java.lang.String);
}
