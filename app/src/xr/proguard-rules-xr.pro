# NuvioXR R8 rules, xr flavor only (wired in app/xr.gradle). xr-runtime's JNI rules are in xr-runtime/consumer-rules.pro.

# P6.7a: theater/TheaterAss.kt reads these private fields of the libass AAR's AssHandler by name. Renamed, styled
# (ASS) subtitles lose frame-exact timing and margin tracking in the theater.
-keepnames class com.nuvio.tv.libass.media.AssHandler
-keepclassmembers class com.nuvio.tv.libass.media.AssHandler {
    private int[] margins;
    private final androidx.media3.exoplayer.video.VideoFrameMetadataListener videoFrameMetadataListener;
}

# D127: Gson writes field names into files that the next release reads. With other names it reads nulls: the home screen
# crashes, marks not yet sent to the account are lost. Upstream keeps some packages, not these. All of data, core and domain,
# so that a class upstream stores later is covered; xr-scripts/check_stored_names.py checks every release build.
-keepclassmembers class com.nuvio.tv.data.**, com.nuvio.tv.core.**, com.nuvio.tv.domain.** {
    !static !transient <fields>;
}
