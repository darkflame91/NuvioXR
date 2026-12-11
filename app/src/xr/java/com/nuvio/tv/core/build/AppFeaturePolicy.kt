package com.nuvio.tv.core.build

// NuvioXR copy of src/full/java/com/nuvio/tv/core/build/AppFeaturePolicy.kt (excluded from xr by app/xr.gradle).
// Same values as full except that the in-app updater is off. Keep in sync with full after upstream merges.
object AppFeaturePolicy {
    val pluginsEnabled: Boolean = true
    val inAppUpdatesEnabled: Boolean = false
    val inAppTrailerPlaybackEnabled: Boolean = true
    val youTubeTrailerPlaybackEnabled: Boolean = true
    val externalTrailerPlaybackEnabled: Boolean = true
    val supportNuvioEnabled: Boolean = true
    val trailerPlaybackMode: TrailerPlaybackMode = TrailerPlaybackMode.IN_APP
    val imdbRatingLogoEnabled: Boolean = true
}
