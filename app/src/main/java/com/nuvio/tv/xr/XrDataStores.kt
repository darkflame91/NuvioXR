package com.nuvio.tv.xr

/**
 * NuvioXR-owned DataStore names. In `src/main` so the one-line hook H23 in `ProfileDataStoreFactory` can list them as
 * local-only in every flavor; only the xr flavor creates these stores.
 */
object XrDataStores {
    /** Per-profile HMD view settings and per-title overrides; local-only, never synced. */
    const val VIEW_SETTINGS_FEATURE = "xr_view"
}
