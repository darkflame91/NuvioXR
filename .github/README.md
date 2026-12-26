<div align="center">

# NuvioXR

**Nuvio TV for VR headsets: your films on a huge screen, in 2D and real 3D.**

[Download](https://github.com/darkflame91/NuvioXR/releases/latest) · [All releases](https://github.com/darkflame91/NuvioXR/releases) · [Report a problem](https://github.com/darkflame91/NuvioXR/issues/new/choose)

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
./gradlew :app:assembleXrDebug
```

Copy `local.example.properties` to `local.properties` first; services without a key are left out.

## Thanks

To the [Nuvio team and all contributors](https://github.com/NuvioMedia/NuvioTV/graphs/contributors): nearly all of the app is their work. To support its development, see [Support Nuvio](https://nuvio.tv/support); NuvioXR itself takes no donations. The other projects and models we use are listed in [xr-licenses/NOTICE-NUVIOXR.md](../xr-licenses/NOTICE-NUVIOXR.md).

## Licence

[GNU General Public License v3.0](../LICENSE)
