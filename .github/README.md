<div align="center">

<img src="nuvioxr-icon.svg" width="120" alt="">

# NuvioXR

**Nuvio TV for VR headsets: your films on a huge screen, in 2D and real 3D.**

[Download](https://github.com/darkflame91/NuvioXR/releases) · [Report a problem](https://github.com/darkflame91/NuvioXR/issues/new/choose)

</div>

NuvioXR is an **unofficial**, free, non-commercial version of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV). It is not made, tested or supported by the Nuvio team. Please report problems with NuvioXR here and not to them.

## What it adds

- A theater with an adjustable screen: size, distance, curve, tilt and height
- 3D films: side by side, top and bottom, frame packed, MV-HEVC, MVC from MKV files and Blu-ray images
- Adjustable 3D depth, and 2D films turned into 3D on the headset
- Dolby Vision and HDR10 films shown in natural colours
- VR180 and 360 degree videos
- Surroundings (camp, home theater, grand theater, your room) and a glow behind the screen
- Controllers with a pointer, and subtitles you can place in depth

Everything else, from addons to your library, works as in Nuvio TV. You bring your own sources; the app contains none.

## Install

Tested on the Quest 2 only. Other headsets with OpenXR may work.

1. Turn on developer mode for the headset.
2. Download the APK from the [releases](https://github.com/darkflame91/NuvioXR/releases) and install it, for example with SideQuest or `adb install`.
3. The app finds later versions by itself.

Versions look like `1.2.0-xr-1.0`: the Nuvio TV release it is built on, then our own version.

## Build

```bash
git clone https://github.com/darkflame91/NuvioXR.git
cd NuvioXR
cp local.example.properties local.properties
keytool -genkeypair -keystore ../nuvioxr-debug.jks -storepass android -keypass android -alias android \
  -dname "CN=Android Debug" -keyalg RSA -validity 10000
export NUVIO_RELEASE_STORE_FILE="$PWD/../nuvioxr-debug.jks" NUVIO_RELEASE_KEY_ALIAS=android
export NUVIO_RELEASE_STORE_PASSWORD=android NUVIO_RELEASE_KEY_PASSWORD=android
./gradlew :app:assembleXrDebug
```

Services without a key in `local.properties` are left out. An app signed with your own key can't be updated with our releases.

## Thanks

To the [Nuvio team and all contributors](https://github.com/NuvioMedia/NuvioTV/graphs/contributors): nearly all of the app is their work. To support its development, see [Support Nuvio](https://nuvio.tv/support). That page belongs to the Nuvio team, and nothing given there goes to NuvioXR. The other projects and models we use are listed in [xr-licenses/NOTICE-NUVIOXR.md](../xr-licenses/NOTICE-NUVIOXR.md).

## Privacy

No ads and no tracking; see [PRIVACY.md](../PRIVACY.md).

## Licence

[GNU General Public License v3.0](../LICENSE)
