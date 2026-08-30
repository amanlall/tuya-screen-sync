# Wipro Lights

Control a **Wipro B22 12.5W Wi-Fi Smart LED Bulb** from Python: set colours from
the command line, and sync the bulb to the dominant colour on your screen.

## How this works

The Wipro Next Smart Home app is a **rebranded Tuya app** (its Play Store listing
is signed by `www.tuya.com`). The bulb is therefore a standard Tuya WiFi device
and speaks the documented Tuya LAN protocol, so this project drives it directly
over your WiFi with [tinytuya](https://github.com/jasonacox/tinytuya).

That choice matters. Tuya's *cloud* API adds 300-800ms per command and enforces a
daily quota - fine for "turn the light red", useless for screen sync. Local LAN
control is 20-50ms and unmetered.

## Setup

### 1. Install

```
python -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
```

### 2. Phase 0 - get the local key

This is the only manual step and takes about 15 minutes. Every Tuya device
encrypts its LAN traffic with a per-device **local key**, and the only supported
way to read that key is to link your app account to a free Tuya developer project.

1. Go to **iot.tuya.com**, create a free account, then
   **Cloud -> Development -> Create Cloud Project**.
   - **Data Center: India.** This must match the region your Wipro account was
     created in or the device list comes back empty.
   - Enable the APIs: *IoT Core*, *Authorization*, *Smart Home Scene Linkage*.
   - Save the **Access ID** and **Access Secret**.
2. In the project, open **Devices -> Link App Account -> Add App Account**. A QR
   code appears. Scan it with the **Wipro Next Smart Home app** (the scan icon at
   the top right of the app's home screen - it is the Tuya scanner underneath).
   Your bulb should then be listed in the project.
3. Run the wizard and enter the Access ID, Access Secret, and region `in`:

   ```
   .venv\Scripts\python.exe -m tinytuya wizard
   ```

   It writes `devices.json` containing each device's **id** and **key**.
4. Let `setup` do the rest:

   ```
   .venv\Scripts\python.exe -m wipro_lights setup
   ```

   The wizard knows each device's id and key but usually not its address,
   because the local poll it runs relies on the same UDP broadcasts Windows
   Firewall drops. Since a local key only decrypts its own device, `setup`
   sweeps the network and tries each key against each address, which identifies
   them unambiguously. It works out the protocol version too, spots which
   device is the colour bulb, and writes `.env` for you.

   If you own more than one colour bulb it will list them and ask you to pick:

   ```
   .venv\Scripts\python.exe -m wipro_lights setup --device <device-id>
   ```

   To fill `.env` in by hand instead, copy `.env.example` and set
   `BULB_DEVICE_ID`, `BULB_LOCAL_KEY` and `BULB_IP`. Leave `BULB_VERSION=auto`
   and the protocol version is detected on first connect.

### 3. Check it works

```
.venv\Scripts\python.exe -m wipro_lights status
.venv\Scripts\python.exe -m wipro_lights demo
.venv\Scripts\python.exe -m wipro_lights latency
```

`demo` cycles the bulb through seven colours. `latency` should report a median
well under 60ms; several hundred means traffic is not staying on the LAN.

## Usage

```
python -m wipro_lights discover              # find Tuya devices on the LAN
python -m wipro_lights status                # show current state
python -m wipro_lights on / off
python -m wipro_lights set red
python -m wipro_lights set "#ff8800" --brightness 80
python -m wipro_lights set 255 136 0
python -m wipro_lights white --temp 20       # warm white
python -m wipro_lights demo                  # colour cycle smoke test
python -m wipro_lights latency               # measure round-trip time
python -m wipro_lights monitors              # list displays
python -m wipro_lights preview               # compare extraction modes, no bulb needed
python -m wipro_lights sync                  # screen sync in the terminal
python -m wipro_lights tray                  # screen sync from the system tray
```

## Screen sync

`sync` captures your screen, reduces it to one colour, and pushes that to the
bulb. `tray` does the same from a tray icon that is painted in the current
colour, with menu options for mode, monitor and update rate.

### Extraction modes

Compare them live on your own content with `preview`, then pick one with `--mode`.

| Mode | Behaviour |
|---|---|
| `average` | Mean of all pixels. Fast and stable, but mixed content averages to muddy grey. |
| `boosted` | Mean, then pushed toward full saturation. Livelier, still not very accurate. |
| `dominant` | **Default.** Hue histogram weighted by saturation and brightness, so a small vivid patch beats a large grey expanse - like the eye does. Falls back to `boosted` when the screen genuinely has no colour in it. |

The difference is easy to see. On a grey screen with a small pink patch,
`average` returns `#403b3f` (muddy grey) while `dominant` returns `#ff00c8`.

### Tuning

| Flag | Default | Notes |
|---|---|---|
| `--fps` | 5 | Updates per second. Start here and raise toward 10 while watching for errors - Tuya bulbs get sluggish or drop their socket when flooded. |
| `--alpha` | 0.35 | Smoothing. Lower is calmer, 1.0 disables it. Stops flashing content strobing the room. |
| `--threshold` | 2.0 | Skip sending when the colour barely changed. On a static screen this drops traffic to almost nothing. |
| `--stride` | 8 | Sample every Nth pixel. Higher is faster and slightly coarser. |
| `--monitor` | primary | Index from `monitors`. |
| `--capture` | auto | `dxcam`, `mss`, or `auto`. |
| `--brightness-follow` | off | Also track screen luminance with bulb brightness. |

### Capture backends

Screen capture, not the network, is the main CPU cost. Measured on this machine
at 2880x1800:

| Backend | Time per grab |
|---|---|
| `mss` (GDI) | ~50ms |
| `dxcam` (DXGI Desktop Duplication) | ~0.3ms |

`dxcam` is used automatically when installed and falls back to `mss` on any
failure. It is requested in BGRA because asking it for RGB routes the conversion
through OpenCV, which is a dependency this project does not need.

DXGI returns no frame when the desktop has not changed since the last call. That
is not an error - nothing changed means the colour has not changed - so the
previous frame is reused.

## Desktop app

The tray app can be built into a standalone Windows executable that installs
per-user and starts with Windows. It bundles Python, so an installed copy runs
on a machine that has no Python at all.

### Build and install

```
powershell -ExecutionPolicy Bypass -File tools\build.ps1 -Clean
powershell -ExecutionPolicy Bypass -File tools\install.ps1
```

`build.ps1` regenerates the icon, runs PyInstaller, and then runs the frozen
executable's own self-test, so a packaging mistake fails the build instead of
turning into an app that silently refuses to start.

`install.ps1` installs to `%LOCALAPPDATA%\Programs\WiproLights` - no
administrator rights, nothing written outside your profile. It adds Start Menu
shortcuts, registers the app in Add/Remove Programs, and sets it to run at
login. Useful switches:

| Switch | Effect |
|---|---|
| `-NoStartup` | Do not start with Windows |
| `-DesktopShortcut` | Also add a desktop shortcut |
| `-NoLaunch` | Do not start the app after installing |
| `-InstallDir <path>` | Install somewhere else |

### Uninstall

Through **Settings > Apps > Wipro Lights**, or directly:

```
powershell -ExecutionPolicy Bypass -File "%LOCALAPPDATA%\Programs\WiproLights\uninstall.ps1"
```

Settings and logs are kept so a reinstall does not mean configuring the bulb
again. Pass `-PurgeSettings` to remove those too.

### Using it

The tray icon is a filled circle in whatever colour the bulb is currently
showing; a hollow grey ring means it cannot reach the bulb. Right-click for
sync on/off, mode, monitor, update rate and **Settings...**.

The settings window handles everything the CLI does, so an installed copy never
needs a terminal: it scans the network for bulbs, fetches the local key from
your Tuya account, tests the connection by flashing the bulb, and exposes every
sync tuning knob plus the "start with Windows" option.

### Where things live

| | |
|---|---|
| Program | `%LOCALAPPDATA%\Programs\WiproLights` |
| Settings | `%APPDATA%\WiproLights\config.json` |
| Log | `%APPDATA%\WiproLights\wipro-lights.log` |

Settings deliberately live outside the program folder: an installed app should
not be rewriting its own install directory, and keeping them separate means an
upgrade or reinstall preserves your configuration.

### Behaviour worth knowing

- **It remembers how you left it.** Sync on/off, mode, monitor and update rate
  are saved and restored at the next login.
- **It survives a boot with no network.** At login the WiFi stack is often not
  ready yet, so a failed connection retries with backoff (3s up to 60s) rather
  than giving up. The icon stays a grey ring until the bulb answers.
- **It recovers if the bulb disappears.** A run of failed sends is treated as a
  dead connection, so the app reconnects instead of spinning on a broken socket.
- **Only one copy runs.** A named mutex means the startup entry plus a manual
  launch cannot leave two tray icons fighting over the same bulb.
- **Diagnostics go to the log.** A windowed app has no console, so if something
  looks wrong the log file is the place to look. `WiproLights.exe --selftest`
  writes a full check of capture, imports and configuration there.

Measured while syncing at 5fps: about 3% of one CPU core and 150MB of RAM.

## Troubleshooting

**`tinytuya scan` finds nothing, but the bulb works in the app.**
Tuya devices announce themselves with UDP broadcasts, which Windows Firewall
drops by default unless an inbound rule exists. This is why `wipro_lights
discover` sweeps TCP port 6668 instead - that path is unaffected. Use it.

**The wizard returns zero devices.**
Wrong data center. The project region must match where the app account was
created. Try India first, then Western America and Central Europe.

**"Check device key or version" / "Unexpected Payload from Device".**
Almost always a stale local key. It is regenerated every time the bulb is
re-paired in the app, so re-run `python -m tinytuya wizard` and update `.env`.
It can also mean `BULB_IP` points at a different Tuya device - if you own more
than one, confirm which is which with `discover`.

**Nothing is found on the network at all.**
The bulb is 2.4GHz-only and cannot join a 5GHz band. Your PC may be on the 5GHz
SSID; that is usually fine because most routers bridge both bands onto one
subnet, but a separate guest SSID or AP/client isolation will break it.

**Colours look washed out or wrong.**
Try `--mode dominant` (the default) and compare against `preview`. If the bulb
lags behind the screen, lower `--fps` rather than raising it; a flooded bulb
queues commands and falls further behind.

## Layout

```
wipro_lights/
  config.py    load and validate .env
  colour.py    conversions, named colours, perceptual distance
  bulb.py      BulbController - the only module that knows about Tuya
  capture.py   screen capture, dxcam with mss fallback
  extract.py   the three extraction algorithms
  sync.py      capture -> extract -> smooth -> threshold -> send
  tray.py      system tray front end
  cli.py       argparse entry point
```

## Security note

`.env`, `devices.json` and `snapshot.json` contain the bulb's local key and your
Tuya cloud credentials. They are gitignored - keep them that way.
