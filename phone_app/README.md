# Light Camera for Android

A Philips WiZ bulb on the same Wi-Fi copies what you are watching. No PC and
no account: the app finds the bulb and talks to it directly.

## Modes

| Mode | Follows | Battery | Notes |
|---|---|---|---|
| Camera | a TV or monitor the phone films | medium | 320x240 pictures, every one looked at (30 a second); only the box is read |
| Phone screen | this phone's own screen | low | No camera. A 192-pixel copy of the screen, only when it changes, up to 30 a second. Protected apps (Netflix and others) share black |
| Music | the sound in the room | low | Loudness and beats only; nothing is recorded |
| Colour & scenes | a colour, white or a WiZ scene you pick | none | Set once; the bulb plays scenes (Ocean, Fireplace, Party...) by itself, at the speed you pick |

Camera, Phone screen and Music run in a background service with a
notification, so they keep going with the phone locked. Stop (in the app or
the notification) puts the bulb back as it was.

Speed: a scene cut or a black screen reaches the bulb about a tenth of a
second after the camera sees it; small changes go out twice a second so
camera noise does not make the bulb flicker. Music always stays at twice a
second. Only if Android reports the phone overheating does the app slow to
4 pictures a second.

## Light style

For Camera, Phone screen and Music:

| Response | What the bulb does |
|---|---|
| Instant | Jumps to each new colour (the default) |
| Fast | Blends over about a quarter of a second |
| Smooth | Glides over about a second |
| Ambient | Drifts over several seconds |

| Look | |
|---|---|
| Natural | Colours as seen (the default) |
| Vivid | More saturated colours; whites and greys stay as they are |
| Cinema | About half the brightness and warmer whites, for a dark room |

Whatever the style, black goes dark at once, and the bulb never gets more
than 10 commands a second.

## Colour matching

Red, green and blue already come out exactly. Other colours can drift, because
a camera and a bulb each see colour a little differently. Colour matching fixes
that by eye: open **Light style > Colour matching**, pick a colour (nine spectrum
hues, three film tones, or one of your own) and match the bulb to the screen.
Shade, richness and brightness are sliders, and the bulb follows them as you move.

- Matches are shared by every mode and kept on this phone.
- Camera mode can also record what the camera saw for a colour ("Camera sees
  it", with the calibration page open on the TV), and then matches on that.
- A running mode pauses while you match and carries on afterwards.
- Colours without a match are left as they are, and so are black and greys.
- The switch turns all matches off. Matching is not offered for white-only bulbs.

## Use

1. Open the app. It finds the bulb (or lets you pick one with Blink and Use).
2. Pick a mode and tap Start.
3. Camera only: prop the phone up, drag a box just inside the screen, and for
   accurate colours open the address the app shows in a browser on that
   screen, then tap Calibrate.
4. Lock the phone.

On Realme, OPPO and OnePlus phones also allow background activity
(App settings > Battery usage), or the phone may stop the app when locked.

## Install

Download `LightCamera-<version>.apk` (for example `LightCamera-1.3.apk`), open it, and allow installs from that app if
asked. Every build from 1.2 on is signed with the same release key, so a new
version installs over the old one and keeps your bulb and calibration.

Versions 1.0 and 1.1 were signed with a throwaway key: uninstall them once
before installing 1.2, or Android says "App not installed".

## Build and test

GitHub builds a signed APK and a Play Store bundle (`.aab`) on every push
that changes `phone_app/` (Actions > Android app > light-camera-<version>), after
running the unit tests. The release key is not in this repository; CI reads
it from three repository secrets: `LC_KEYSTORE_BASE64` (the PKCS12 file,
base64), `LC_KEYSTORE_PASSWORD` and `LC_KEY_ALIAS`. Keep a backup of the key:
without it, no update can ever install over this app again.

Publishing on Google Play: see [PLAY_STORE.md](PLAY_STORE.md). Privacy
policy: [PRIVACY.md](PRIVACY.md).
`Core.java` is checked against `assets/lightcore.js`; after changing
`lightcore.js`, run `node phone_app/tools/make_core_fixture.js` to record
its behaviour again.
