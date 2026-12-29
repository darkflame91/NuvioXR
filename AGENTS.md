# NuvioXR

This repository is **NuvioXR**, an unofficial VR version of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV) for Android headsets.

- **Read [.github/README.md](.github/README.md) first.** It describes this app: features, headsets, known limits, formats that don't work, build steps. The `README.md` in the root, `CONTRIBUTING.md` and the other documents in the root come from Nuvio TV and describe the TV app.
- What changed in NuvioXR: [XR_CHANGELOG.md](XR_CHANGELOG.md). Nuvio TV's own changes are in its releases.
- Our code: `app/src/xr*`, `app/src/testXr*`, `app/xr.gradle`, the packages `com.nuvio.tv.xr` in `app/src/{main,test,androidTest}`, the modules `xr-runtime` (OpenXR, C++) and `xr-bitstream` (3D video streams, discs), `xr-scripts`, `xr-licenses`. Nearly everything else is Nuvio TV's and is merged from there with each release.
- Files of Nuvio TV are changed only by single lines marked `NuvioXR H<number>`. Keep it that way: `python3 xr-scripts/upstream_sync.py hooks check`.
- Build: `./gradlew :app:assembleXrDebug` (needs a signing key, see the README). Tests: `./gradlew :app:testXrDebugUnitTest :xr-runtime:testDebugUnitTest :xr-bitstream:test`.
- Playback is ExoPlayer (Media3) only. The mpv player is still in the settings, but unsupported here.
- Problems with NuvioXR go to this repository's issues, not to the Nuvio team.
