# NuvioXR R8 rules, xr flavor only (wired in app/xr.gradle). xr-runtime's JNI rules are in xr-runtime/consumer-rules.pro.

# P6.7a: theater/TheaterAss.kt reads these private fields of the libass AAR's AssHandler by name. Renamed, styled
# (ASS) subtitles lose frame-exact timing and margin tracking in the theater.
-keepnames class com.nuvio.tv.libass.media.AssHandler
-keepclassmembers class com.nuvio.tv.libass.media.AssHandler {
    private int[] margins;
    private final androidx.media3.exoplayer.video.VideoFrameMetadataListener videoFrameMetadataListener;
}
