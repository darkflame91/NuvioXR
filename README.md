<div align="center">

<h1>
<picture>
<source media="(prefers-color-scheme: dark)" srcset=".github/images/nuvioxr-logo-dark.png">
<img src=".github/images/nuvioxr-logo-light.png" width="420" alt="NuvioXR">
</picture>
</h1>

**Nuvio for VR headsets - Quest, Pico and most other XR devices**

> **THIS IS AN UNOFFICIAL PORT OF [NuvioTV](https://github.com/NuvioMedia/NuvioTV).**

**Free open-source media app. Bring your own sources. Nuvio turns them into a library with artwork, ratings, subtitles, and your place saved on every screen.**

[Download](https://github.com/darkflame91/NuvioXR/releases) · [Report a problem](https://github.com/darkflame91/NuvioXR/issues/new?template=nuvioxr_problem.yml) · [Compatible Headsets](#headsets)

</div>

NuvioXR is an **unofficial**, XR port of [NuvioTV](https://github.com/NuvioMedia/NuvioTV). It is not made, tested or supported by the Nuvio team. Please report problems with NuvioXR here and not to them.

## Screenshots

<table>
<tr>
<td colspan="2"><img src=".github/images/theater.jpg" alt="A film on the big screen in the theater"><br>The theater: your film on a big, curved screen</td>
</tr>
<tr>
<td width="50%"><img src=".github/images/controls.jpg" alt="The control bar at the bottom of the picture"><br>The controls</td>
<td width="50%"><img src=".github/images/view-menu.jpg" alt="The view settings menu in the theater"><br>View settings: screen, 3D and surroundings</td>
</tr>
<tr>
<td width="50%"><img src=".github/images/camp.jpg" alt="A projector screen in a meadow at night with moon and lake"><br>Surroundings: camp</td>
<td width="50%"><img src=".github/images/home-theater.jpg" alt="A small dark home theater with a large screen"><br>Surroundings: home theater</td>
</tr>
<tr>
<td width="50%"><img src=".github/images/grand-theater.jpg" alt="A large classic theater with rows of red seats and curtains beside the screen"><br>Surroundings: grand theater</td>
<td width="50%"><img src=".github/images/glow.jpg" alt="A soft glow around the screen"><br>Glow behind the screen, in the colours of the picture</td>
</tr>
</table>

Film in the pictures: "Big Buck Bunny", (c) Blender Foundation, [peach.blender.org](https://peach.blender.org), licensed under [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/). The pictures show the film inside the app.

## Major Features
 - **Plays pretty much ALL popular 2D / 3D / VR formats, with automatic format detection.**
   - Yes, ALL. **4K 3D DV MV-HEVC**? Yeah. **3D-MVC ISO**? Yup. **EAC with spatial audio?** Yes. **SBS / HSBS / OU / HOU?** Of course, and more! If it's not on [this list](#formats-that-dont-work), it should work!
 - **Based on and kept updated with the official Nuvio TV project.**
   - So you always have that fresh beta-release goodness!
 - **Fullscreen theater view with complete customization.**
   - Be the master of time and space! Or at least the master of screen size, distance, curve, tilt, height and sharpness!
 - **Dynamic bias lighting, windowed player, passthrough mode, and a variety of environments**
   - For when the vibe matters.
 - **Realtime 2D to 3D conversion.**
   - YMMV depending on device, honestly don't expect great results in general, but it works!

And more! The complete list of features is below.

## Coming Soon
 - Virtual Surround Sound
 - Revamped player control bar and menus in player mode.
 - 3D mode for the rest of the app
 - Menu support in Blu-ray ISO's
 - Trakt, Simkl, MDBList, Premiumize registration.
 - More environments!

## All Features

**Theater**

- Browse in a window, watch in the theater. One button moves the film between the two while it plays.
- The first film opens in the theater. After that, films open in the player you last chose.
- Set the size, distance, curve, tilt and height of the screen, and recenter the view.
- Picture sharpness in five steps, or off.
- The headset's refresh rate follows the film, up to 120 Hz.

**3D films**

- Side by side and top and bottom, in half or full size.
- MV-HEVC, and MVC from MKV files, M2TS files and 3D Blu-ray ISO images.
- Alternating frames (left and right in turn, at 48 to 60 frames per second).
- Most 3D is recognised by itself. You can also choose the type and swap the eyes; the app remembers it for that file.
- 3D depth strength from -10 (flat) to +10. 0 is as filmed; "+" brings the scene nearer to you.

**2D to 3D**

- Gives ordinary films depth. It is off until you turn it on.
- The depth is estimated on the headset, so it is approximate.
- Four models to choose from: ZipDepth and EdgePad, each also in a smaller version (int8). EdgePad can run on the graphics chip instead of the processor.

**Picture and discs**

- HDR10, HLG and Dolby Vision films, converted to natural colours for the headset's screen.
- Blu-ray images (ISO): the main film starts by itself. You can pick the disc's other titles, and its chapters if "Show Chapters" is on in the settings.

**VR videos**

- VR180 and 360 degree videos, flat or in 3D, also fisheye and cubemap.
- Spatial sound for VR videos that carry it (ambisonics): the sound stays in its place when you turn your head.

**Surroundings**

- Camp, grand theater, home theater, your own room (passthrough) or plain black.
- In the three scenes the light comes up when you pause.
- A glow behind the screen, neutral or in the colours of the picture. It works in black, in your room and in the home theater.

**Subtitles**

- They float in front of the picture in 3D, at a depth you can set. If a 3D Blu-ray image has its own subtitle depth, that is used.
- You can shift their timing in the theater.

**Controls**

- Point with either controller and pull the trigger, or point with your hand and pinch.
- In the theater the thumbstick moves through the buttons. B or Y closes what is open, then leaves the film.
- Every menu in the theater has a Close button. A click beside the menu closes it too.

Nearly everything else, from addons to your library, works as in Nuvio TV. You bring your own sources; the app contains none.

## Headsets

Tested on the Quest 2 only. Most other XR-based devices should work, and are theoretically supported, but haven't been tested.

- **Should work:** Quest 3, 3S and Pro; Pico 4 and 4 Ultra; Samsung Galaxy XR.
- **Might work:** Quest 1; Pico Neo 3 and G3; HTC Vive Focus 3, XR Elite and Focus Vision; Xreal Aura.
- **No theater:** Pico G2, Neo 1 and Neo 2; HTC Vive Focus, Focus Plus and Flow; Xreal glasses with a phone, Beam or Beam Pro. Use the normal Nuvio TV there.

If you try one of these, please [share a Compatibility Report](https://github.com/darkflame91/NuvioXR/issues/new?template=compatibility_report.yml).

## Known limits

- Tested on the Meta Quest 2 only.
- No HDR output: HDR and Dolby Vision are always converted to standard dynamic range.
- 3D shows in the theater only. In the window, 3D films play flat or as they are stored in the file.
- Surround sound in films is not turned into spatial sound.
- Spatial sound in VR videos has no effect over Bluetooth.
- Unusually large VR360 videos might not play.
- Some rare formats don't work or lose something; see [Formats that don't work](#formats-that-dont-work).
- Very demanding 3D films can be too much for the headset. The app then says so and plays them in 2D.
- If a scene or the glow is too much for the headset, the app turns it off.
- The source of a disc image must allow jumping inside the file.
- Signing in to Trakt, Simkl, MDBList and Premiumize is not possible yet.
- TV features such as audio passthrough, frame rate matching settings and external players are left out.
- The mpv player is available, but unsupported and might behave unexpectedly. Use ExoPlayer.
- No localization yet for XR-specific strings. English only for the time being.

## Formats that don't work

This is pretty much an exhaustive list. These formats are rarely used, and will not be supported unless there's good reason to. If something else fails, please [report it](https://github.com/darkflame91/NuvioXR/issues/new?template=nuvioxr_problem.yml).

**Depends on your headset**

- **AV1:** XR2 Gen1 and older devices (Quest 2 and equivalent) don't have AV1 hardware decoders. They can handle up to 1080p with software decoding, but struggle with anything higher. Gen2 and higher shouldn't face any issues.

**HDR and Dolby Vision**
- XR headsets do not support HDR and Dolby Vision. Videos will play correctly, but all HDR is converted to SDR for playback. For HDR10+ and Dolby Vision profile 7 (UHD Blu-ray) the app starts from the HDR10 picture and leaves out their extra scene-by-scene data.
- Dolby Vision profile 5 in HLS streams doesn't play. Files do.

**3D and VR**

Plays as an ordinary 2D video, with one eye's view:

- MV-HEVC in MKV files only. (MP4 and MOV files play fine in 3D)
- MVC or MV-HEVC in HLS or DASH streams only. (Files play fine in 3D)
- MVC with interlaced video, 3D with more than two views, and 3D-HEVC.
- A 3D Blu-ray as a folder. Disc images (ISO) play in 3D.

Plays as a 2D video, but looks odd:

- Row or column interlaced, checkerboard and tile format: both eyes' pictures are mixed or in pieces.
- Anaglyph (made for red and cyan glasses): the colours stay red and cyan.
- 2D plus depth map: the grey depth map shows beside the picture.
- VR180 with a mesh projection, from some cameras: flat and bent instead of around you.

Will not play:

- MV-HEVC in TS files.
- Apple Immersive Video.

**Video**

- No VC-1 (some older Blu-rays) or WMV, H.266, ProRes or RealVideo.
- No 10-bit H.264, and 4:2:2 or 4:4:4 video.

**Sound**

- All sound comes out in stereo, also from 5.1 and 7.1. Dolby Atmos and DTS:X play without their height effects.
- Commentary tracks that 'overlay' over the main audio track will not work.
- No MPEG-H, WMA, APE or DSD. AC-4 only if the headset can decode it; the Quest 2 can't.
- Spatial sound in VR videos needs the AmbiX format; the older FuMa plays as ordinary sound.
- Spatial sound with 16 channels (third-order) in Opus can crash the app.

**Subtitles**

- No teletext, SAMI or MicroDVD, and no picture subtitles (`.sup`, `.idx`/`.sub`) as separate files. Inside the film file, picture subtitles should work.

**Discs and files**

- Only Blu-ray images without encryption. DVD, data and encrypted images are refused with a message.
- No disc menus. A disc image is only read, never extracted or run: the app uses its playlists, clip information and streams and ignores everything else, including Java programs (BD-J).
- No WMV, RMVB or OGM files, and no bare `.hevc` streams.
- A few unusual MP4 files, with the whole video in one piece, can take up to a minute to go on after a skip.

## Install

1. Turn on developer mode for the headset.
2. Download the APK from the [releases](https://github.com/darkflame91/NuvioXR/releases) and install it, for example with SideQuest or `adb install`. It installs beside Nuvio TV and doesn't change it.
3. Start NuvioXR from the headset's app library. On a Quest, look under "Unknown sources".
4. The app finds later versions by itself.

Versions look like `1.2.0-xr-1.0`: the Nuvio TV release it is built on, followed by XR version.

## Build

You need JDK 17 or newer, the Android SDK with NDK 29.0.14206865 and CMake 3.22.1, and a network connection for the first build: it fetches a few prebuilt libraries and headers.

```bash
git clone https://github.com/darkflame91/NuvioXR.git
cd NuvioXR
cp local.example.properties local.properties
./gradlew -PprCi=true :app:assembleXrDebug
```

`-PprCi=true` signs the app with your own Android debug key. The app is made for arm64 headsets only.

Services without a key in `local.properties` are left out. An app signed with your own key can't be updated with our releases.

## Thanks

To the [Nuvio team and all contributors](https://github.com/NuvioMedia/NuvioTV/graphs/contributors): nearly all of the app is their work. To support its development, see [Support Nuvio](https://nuvio.tv/support). That page belongs to the Nuvio team, and nothing given there goes to NuvioXR. The other projects and models we use are listed in [xr-licenses/NOTICE-NUVIOXR.md](xr-licenses/NOTICE-NUVIOXR.md).

## Privacy

No ads and no tracking; see [PRIVACY.md](PRIVACY.md).

## Licence

[GNU General Public License v3.0](LICENSE)
