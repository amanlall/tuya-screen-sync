# Light Camera for Android

A Philips WiZ bulb on the same Wi-Fi copies what you are watching. No PC and
no account: the app finds the bulb and talks to it directly.

## Modes

| Mode | Follows | Battery | Notes |
|---|---|---|---|
| Camera | a TV or monitor the phone films | medium | 320x240 pictures at about 15 a second, looked at up to 10 a second (4 with battery saver); about 2 a second after 5 still seconds |
| Phone screen | this phone's own screen | low | No camera. A 192-pixel copy of the screen, only when it changes. Protected apps (Netflix and others) share black |
| Music | the sound in the room | low | Loudness and beats only; nothing is recorded |
| Colour | a colour or white you pick | none | Set once; nothing keeps running |

Camera, Phone screen and Music run in a background service with a
notification, so they keep going with the phone locked. Stop (in the app or
the notification) puts the bulb back as it was. If the phone gets hot, the
app slows down by itself.

## Use

1. Open the app. It finds the bulb (or lets you pick one with Blink and Use).
2. Pick a mode and tap Start.
3. Camera only: prop the phone up, drag a box just inside the screen, and for
   accurate colours open the address the app shows in a browser on that
   screen, then tap Calibrate.
4. Lock the phone.

On Realme, OPPO and OnePlus phones also allow background activity
(App settings > Battery usage), or the phone may stop the app when locked.

## Build and test

GitHub builds the APK on every push that changes `phone_app/`
(Actions > Android app > light-camera-apk), after running the unit tests.
`Core.java` is checked against `assets/lightcore.js`; after changing
`lightcore.js`, run `node phone_app/tools/make_core_fixture.js` to record
its behaviour again.
