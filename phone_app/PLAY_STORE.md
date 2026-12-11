# Publishing Light Camera on Google Play

What the app already does to meet Play's rules (December 2026):

- **Target API 36 (Android 16).** Required for new apps and updates from
  31 August 2026.
- **Signed release build and bundle.** CI makes `LightCamera-1.2.aab` (for
  Play) and `LightCamera-1.2.apk` (to install directly), both signed with the
  same release key.
- **No restricted permissions.** The "ignore battery optimisations" request
  permission was removed (Play reserves it for a few kinds of apps); the app
  opens the battery settings page instead.
- **Foreground service types declared:** `camera`, `mediaProjection`,
  `microphone`, each started only after the user taps Start in that mode.
- **Edge-to-edge** layout, which Android 15+ enforces.
- **Adaptive and themed launcher icon.**
- **WebView** loads only the app's own files (file and content access off).

## What you need to do in Play Console

1. **Developer account** ($25 once) and **identity verification**. Since
   2026 Google also requires developer verification for apps installed outside
   Play in some countries, rolling out worldwide in 2027; a Play developer
   account counts as verified.
2. **New personal account?** Google requires a **closed test with at least
   12 testers for 14 days in a row** before you can publish to everyone.
3. **Play App Signing.** When creating the app, choose to use **your own key**
   and upload the release key (`light-camera-release.p12`, kept outside this
   repository) as the app signing key, using the PEPK tool Play Console offers.
   Then the APK from GitHub and the Play version are signed alike and can
   update each other. (If you let Google make a new key instead, the GitHub
   APK and the Play app cannot update each other; uninstall one first.)
4. **Store listing:** name "Light Camera", short description (for example
   "Make your Philips WiZ bulb copy your TV, screen or music"), 512x512 icon
   (`play_icon_512.png` in this folder), a 1024x500 feature graphic and at
   least 2 phone screenshots.
5. **Privacy policy:** the URL of [PRIVACY.md](PRIVACY.md) on GitHub.
6. **App content:**
   - Data safety: **no data collected, no data shared**. Camera, screen and
     microphone are processed only on the device and never stored or sent.
   - Ads: none. Target audience: 13 and over (or 18+). Content rating
     questionnaire: no violence, user content, gambling, location sharing.
   - **Foreground service declaration** for each type, with a short video of
     it in use (screen recording of tapping Start in Camera, Phone screen and
     Music mode, then locking the phone):
     - camera: "Camera mode keeps reading a TV through the camera with the
       screen locked, to keep the bulb's colour in sync. The user starts and
       stops it; a notification shows while it runs."
     - mediaProjection: "Phone screen mode follows the phone's own screen
       colour for a smart bulb while the user watches videos in other apps."
     - microphone: "Music mode makes the bulb follow the beat of music playing
       in the room, including with the screen locked."
7. Upload `LightCamera-<version>.aab` to the closed test, then production.

For each update, raise `versionCode` and `versionName` in
`app/build.gradle.kts`.
