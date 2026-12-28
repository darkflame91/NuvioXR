<div align="center">

<img src="nuvioxr-icon.svg" width="120" alt="">

# NuvioXR

**Nuvio TV for VR headsets: your films on a huge screen, in 2D and real 3D.**

[Download](https://github.com/darkflame91/NuvioXR/releases) · [Report a problem](https://github.com/darkflame91/NuvioXR/issues/new/choose)

</div>

NuvioXR is an **unofficial**, free, non-commercial version of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV). It is not made, tested or supported by the Nuvio team. Please report problems with NuvioXR here and not to them.

## Screenshots

<table>
<tr>
<td colspan="2"><img src="images/theater.jpg" alt="A film on the big screen in the theater"><br>The theater: your film on a big, curved screen</td>
</tr>
<tr>
<td width="50%"><img src="images/controls.jpg" alt="The control bar at the bottom of the picture"><br>The controls</td>
<td width="50%"><img src="images/view-menu.jpg" alt="The view settings menu in the theater"><br>View settings: screen, 3D and surroundings</td>
</tr>
<tr>
<td width="50%"><img src="images/camp.jpg" alt="A projector screen in a meadow at night with moon and lake"><br>Surroundings: camp</td>
<td width="50%"><img src="images/home-theater.jpg" alt="A small dark home theater with a large screen"><br>Surroundings: home theater</td>
</tr>
<tr>
<td width="50%"><img src="images/grand-theater.jpg" alt="A large classic theater with rows of red seats and curtains beside the screen"><br>Surroundings: grand theater</td>
<td width="50%"><img src="images/glow.jpg" alt="A soft glow around the screen"><br>Glow behind the screen, in the colours of the picture</td>
</tr>
</table>

Film in the pictures: "Big Buck Bunny", (c) Blender Foundation, [peach.blender.org](https://peach.blender.org), licensed under [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/). The pictures show the film inside the app.

## What it adds

**Theater**

- Browse in a window, watch in the theater. One button moves the film between the two while it plays.
- The first film opens in the theater. After that, films open in the player you last chose.
- Set the size, distance, curve, tilt and height of the screen, and recenter the view.
- Picture sharpness in five steps, or off.
- The headset's refresh rate follows the film, up to 120 Hz.

**3D films**

- Side by side and top and bottom, in half or full size.
- MV-HEVC, and MVC from MKV files, M2TS files and 3D Blu-ray images.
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

## Known limits

- Tested on the Meta Quest 2 only.
- No HDR output: HDR and Dolby Vision are always converted to standard dynamic range.
- 3D shows in the theater only. In the window, 3D films play flat or as they are stored in the file.
- Surround sound in films is not turned into spatial sound.
- Spatial sound in VR videos has no effect over Bluetooth. A video with 16-channel Opus sound can crash the app.
- VR180 and 360 degree videos were tested only briefly, and not in every format. Very large ones can stop.
- Interlaced 3D plays in 2D.
- Very demanding 3D films can be too much for the headset. The app then says so and plays them in 2D.
- If a scene or the glow is too much for the headset, the app turns it off.
- Blu-ray menus, DVD images and encrypted discs don't work. The source of a disc image must allow jumping inside the file.
- Signing in to Trakt, Simkl, MDBList and Premiumize is not possible yet.
- IMDb ratings of single episodes are missing.
- TV features such as audio passthrough, frame rate matching settings and external players are left out.
- The mpv player is still in the settings, but it is not supported here. Use ExoPlayer.

## Headsets

Tested on the Quest 2 only. Nobody has tried the others yet, so this is what we expect, not a promise. "Work" here means plain 1080p films in the theater with black surroundings. Everything beyond that, such as 4K, 3D, Dolby Vision, VR video, the surroundings or seeing your own room, depends on the headset.

- **Should work:** Quest 3, 3S and Pro; Pico 4 and 4 Ultra with current system software; Samsung Galaxy XR.
- **Might work:** Quest 1; Pico Neo 3 (with its newest system software) and G3; HTC Vive Focus 3, XR Elite and Focus Vision; Xreal Aura.
- **No theater:** Pico G2, Neo 1 and Neo 2; HTC Vive Focus, Focus Plus and Flow; Xreal glasses with a phone, Beam or Beam Pro. Use the normal Nuvio TV there.

Good to know:

- 3D Blu-ray (MVC) and MV-HEVC films need no special 3D support from the headset, so we know of no reason why they should fail on the others. 4K MV-HEVC films are probably too much for the Quest 1 and then switch to 2D.
- On Pico you may see a second NuvioXR icon that does nothing, and pointing with bare hands may not work. On HTC headsets you need the controllers.
- On the Galaxy XR you can't see your own room behind the screen; it stays black.

If you try one of these, please [tell us how it went](https://github.com/darkflame91/NuvioXR/issues).

## Install

1. Turn on developer mode for the headset.
2. Download the APK from the [releases](https://github.com/darkflame91/NuvioXR/releases) and install it, for example with SideQuest or `adb install`. It installs beside Nuvio TV and doesn't change it.
3. Start NuvioXR from the headset's app library. On a Quest, look under "Unknown sources".
4. The app finds later versions by itself.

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
