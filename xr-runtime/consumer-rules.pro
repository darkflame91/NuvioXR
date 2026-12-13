# Native methods and their JNI callbacks are looked up by name (GetMethodID in nuvio_xr_jni.cpp), so R8 must keep them.
# JNI-resolved targets: XrNative native methods (below), every XrImmersiveSession.onNative* callback, plus framework
# classes only (Context.getApplicationContext, java/lang/String).
-keepclasseswithmembernames class com.nuvio.xr.runtime.** {
    native <methods>;
}
-keepclassmembers class com.nuvio.xr.runtime.XrImmersiveSession {
    *** onNative*(...);
}
