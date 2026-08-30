"""The settings window, so an installed copy never needs a terminal.

Runs as its own process rather than a window inside the tray app. Tk and
pystray both want to own a thread's message loop, and mixing them in one
process is a well known source of deadlocks and silent failures; keeping them
apart is far more robust than being clever.
"""

from __future__ import annotations

import logging
import queue
import threading
import time
import tkinter as tk
from contextlib import suppress
from tkinter import messagebox, ttk

from . import discovery, startup
from .runtime import asset_path
from .bulb import BulbController, BulbError
from .capture import ScreenCapturer
from .config import (
    VALID_VERSIONS,
    AppConfig,
    BulbConfig,
    load_app_config,
    save_app_config,
)
from .extract import MODES

PAD = 8


class SettingsWindow:
    def __init__(self) -> None:
        self.config: AppConfig = load_app_config()
        self.saved = False

        self.root = tk.Tk()
        self.root.title("Wipro Lights - Settings")
        self.root.resizable(False, False)

        icon = asset_path("wipro-lights.ico")
        if icon is not None:
            with suppress(Exception):  # a missing icon is not worth failing over
                self.root.iconbitmap(str(icon))

        # Worker threads never touch Tk directly. They push callables here and
        # the main thread drains the queue, which is the only safe way to get
        # results from a background thread into a Tk widget.
        self._queue: queue.Queue = queue.Queue()

        self._build()
        self._pump()

    # ------------------------------------------------------------- threading

    def _post(self, fn) -> None:
        self._queue.put(fn)

    def _pump(self) -> None:
        while True:
            try:
                self._queue.get_nowait()()
            except queue.Empty:
                break
            except Exception:  # noqa: BLE001 - a bad callback must not stop the pump
                pass
        self.root.after(80, self._pump)

    def _run_bg(self, fn) -> None:
        threading.Thread(target=fn, daemon=True).start()

    def _busy(self, message: str) -> None:
        self.status.set(message)
        self.root.config(cursor="watch")

    def _done(self, message: str) -> None:
        self.status.set(message)
        self.root.config(cursor="")

    # ---------------------------------------------------------------- layout

    def _build(self) -> None:
        notebook = ttk.Notebook(self.root)
        notebook.grid(row=0, column=0, padx=PAD, pady=PAD, sticky="nsew")

        self._build_bulb_tab(notebook)
        self._build_sync_tab(notebook)

        self.status = tk.StringVar(value="")
        bar = ttk.Frame(self.root)
        bar.grid(row=1, column=0, sticky="ew", padx=PAD, pady=(0, PAD))
        bar.columnconfigure(0, weight=1)

        ttk.Label(bar, textvariable=self.status, foreground="#555").grid(
            row=0, column=0, sticky="w"
        )
        ttk.Button(bar, text="Cancel", command=self.root.destroy).grid(row=0, column=1)
        ttk.Button(bar, text="Save", command=self.on_save).grid(
            row=0, column=2, padx=(PAD // 2, 0)
        )

    def _build_bulb_tab(self, notebook: ttk.Notebook) -> None:
        tab = ttk.Frame(notebook, padding=PAD)
        notebook.add(tab, text="Bulb")

        self.var_device_id = tk.StringVar(value=self.config.bulb.device_id)
        self.var_local_key = tk.StringVar(value=self.config.bulb.local_key)
        self.var_ip = tk.StringVar(value=self.config.bulb.ip)
        self.var_version = tk.StringVar(value=self.config.bulb.version_label)

        rows = [
            ("Device ID", self.var_device_id, 34),
            ("Local key", self.var_local_key, 34),
        ]
        for i, (label, var, width) in enumerate(rows):
            ttk.Label(tab, text=label).grid(row=i, column=0, sticky="w", pady=2)
            ttk.Entry(tab, textvariable=var, width=width).grid(
                row=i, column=1, columnspan=2, sticky="ew", pady=2
            )

        ttk.Label(tab, text="Address").grid(row=2, column=0, sticky="w", pady=2)
        self.combo_ip = ttk.Combobox(tab, textvariable=self.var_ip, width=20)
        self.combo_ip.grid(row=2, column=1, sticky="ew", pady=2)
        ttk.Button(tab, text="Scan network", command=self.on_scan).grid(
            row=2, column=2, sticky="ew", padx=(PAD // 2, 0)
        )

        ttk.Label(tab, text="Protocol").grid(row=3, column=0, sticky="w", pady=2)
        ttk.Combobox(
            tab,
            textvariable=self.var_version,
            width=20,
            state="readonly",
            values=["auto"] + [str(v) for v in VALID_VERSIONS],
        ).grid(row=3, column=1, sticky="ew", pady=2)
        ttk.Button(tab, text="Test connection", command=self.on_test).grid(
            row=3, column=2, sticky="ew", padx=(PAD // 2, 0)
        )

        ttk.Separator(tab, orient="horizontal").grid(
            row=4, column=0, columnspan=3, sticky="ew", pady=PAD
        )

        ttk.Label(
            tab,
            text=("Fetch the local key from Tuya. Needed once, and again if the "
                  "bulb is ever re-paired."),
            wraplength=430,
            foreground="#555",
        ).grid(row=5, column=0, columnspan=3, sticky="w", pady=(0, PAD // 2))

        self.var_api_key = tk.StringVar(value=self.config.cloud.api_key)
        self.var_api_secret = tk.StringVar(value=self.config.cloud.api_secret)
        self.var_region = tk.StringVar(value=self.config.cloud.region)

        for i, (label, var) in enumerate(
            [("Access ID", self.var_api_key), ("Access secret", self.var_api_secret)],
            start=6,
        ):
            ttk.Label(tab, text=label).grid(row=i, column=0, sticky="w", pady=2)
            ttk.Entry(tab, textvariable=var, width=34).grid(
                row=i, column=1, columnspan=2, sticky="ew", pady=2
            )

        ttk.Label(tab, text="Region").grid(row=8, column=0, sticky="w", pady=2)
        ttk.Combobox(
            tab,
            textvariable=self.var_region,
            width=20,
            state="readonly",
            values=["in", "us", "us-e", "eu", "eu-w", "cn"],
        ).grid(row=8, column=1, sticky="ew", pady=2)
        ttk.Button(tab, text="Fetch devices", command=self.on_fetch).grid(
            row=8, column=2, sticky="ew", padx=(PAD // 2, 0)
        )

        tab.columnconfigure(1, weight=1)

    def _build_sync_tab(self, notebook: ttk.Notebook) -> None:
        tab = ttk.Frame(notebook, padding=PAD)
        notebook.add(tab, text="Screen sync")
        prefs = self.config.sync

        self.var_mode = tk.StringVar(value=prefs.mode)
        self.var_fps = tk.DoubleVar(value=prefs.fps)
        self.var_alpha = tk.DoubleVar(value=prefs.alpha)
        self.var_threshold = tk.DoubleVar(value=prefs.threshold)
        self.var_stride = tk.IntVar(value=prefs.stride)
        self.var_brightness = tk.BooleanVar(value=prefs.brightness_follow)
        self.var_startup = tk.BooleanVar(value=startup.is_enabled())

        ttk.Label(tab, text="Colour mode").grid(row=0, column=0, sticky="w", pady=2)
        mode_frame = ttk.Frame(tab)
        mode_frame.grid(row=0, column=1, sticky="w", pady=2)
        for mode in MODES:
            ttk.Radiobutton(
                mode_frame, text=mode.capitalize(), value=mode, variable=self.var_mode
            ).pack(side="left", padx=(0, PAD))

        descriptions = {
            "average": "Mean of all pixels. Stable, but tends to muddy grey.",
            "boosted": "Mean, pushed toward full saturation. Livelier.",
            "dominant": "Most prominent hue, ignoring greys. Best ambilight feel.",
        }
        self.mode_hint = ttk.Label(tab, foreground="#555", wraplength=430)
        self.mode_hint.grid(row=1, column=0, columnspan=3, sticky="w", pady=(0, PAD))
        self.var_mode.trace_add(
            "write",
            lambda *_: self.mode_hint.config(
                text=descriptions.get(self.var_mode.get(), "")
            ),
        )
        self.mode_hint.config(text=descriptions.get(prefs.mode, ""))

        ttk.Label(tab, text="Monitor").grid(row=2, column=0, sticky="w", pady=2)
        self.monitors = ScreenCapturer().list_monitors()
        self.monitor_labels = [
            f"{m.index}: {m.width}x{m.height} at ({m.left}, {m.top})"
            for m in self.monitors
        ]
        current = next(
            (lbl for lbl, m in zip(self.monitor_labels, self.monitors)
             if m.index == prefs.monitor),
            self.monitor_labels[0] if self.monitor_labels else "",
        )
        self.var_monitor = tk.StringVar(value=current)
        ttk.Combobox(
            tab, textvariable=self.var_monitor, values=self.monitor_labels,
            state="readonly", width=32,
        ).grid(row=2, column=1, columnspan=2, sticky="ew", pady=2)

        sliders = [
            ("Updates per second", self.var_fps, 1, 20, 1,
             "Higher is more responsive. Too high and the bulb queues commands and lags."),
            ("Smoothing", self.var_alpha, 0.05, 1.0, 0.05,
             "Lower is calmer. 1.0 follows the screen with no easing at all."),
            ("Change threshold", self.var_threshold, 0.0, 20.0, 0.5,
             "Skip sending when the colour barely moved. Higher means less traffic."),
        ]
        row = 3
        for label, var, lo, hi, step, hint in sliders:
            ttk.Label(tab, text=label).grid(row=row, column=0, sticky="w", pady=2)
            ttk.Spinbox(
                tab, textvariable=var, from_=lo, to=hi, increment=step, width=8
            ).grid(row=row, column=1, sticky="w", pady=2)
            ttk.Label(tab, text=hint, foreground="#555", wraplength=300).grid(
                row=row, column=2, sticky="w", padx=(PAD, 0)
            )
            row += 1

        ttk.Label(tab, text="Pixel sampling").grid(row=row, column=0, sticky="w", pady=2)
        ttk.Spinbox(
            tab, textvariable=self.var_stride, from_=1, to=32, increment=1, width=8
        ).grid(row=row, column=1, sticky="w", pady=2)
        ttk.Label(
            tab, text="Use every Nth pixel. Higher is faster and slightly coarser.",
            foreground="#555", wraplength=300,
        ).grid(row=row, column=2, sticky="w", padx=(PAD, 0))
        row += 1

        ttk.Checkbutton(
            tab, text="Follow screen brightness as well as colour",
            variable=self.var_brightness,
        ).grid(row=row, column=0, columnspan=3, sticky="w", pady=(PAD, 0))
        row += 1

        ttk.Separator(tab, orient="horizontal").grid(
            row=row, column=0, columnspan=3, sticky="ew", pady=PAD
        )
        row += 1

        ttk.Checkbutton(
            tab, text="Start Wipro Lights when I sign in to Windows",
            variable=self.var_startup,
        ).grid(row=row, column=0, columnspan=3, sticky="w")

        tab.columnconfigure(2, weight=1)

    # --------------------------------------------------------------- actions

    def on_scan(self) -> None:
        self._busy("Scanning the network...")

        def work() -> None:
            try:
                found = discovery.sweep()
            except Exception as exc:  # noqa: BLE001
                self._post(lambda: self._done(f"Scan failed: {exc}"))
                return

            def apply() -> None:
                self.combo_ip["values"] = found
                if found and not self.var_ip.get():
                    self.var_ip.set(found[0])
                if found:
                    self._done(f"Found {len(found)} Tuya device(s) on the network.")
                else:
                    self._done("No Tuya devices answered. Is the bulb powered on?")

            self._post(apply)

        self._run_bg(work)

    def on_fetch(self) -> None:
        api_key = self.var_api_key.get().strip()
        api_secret = self.var_api_secret.get().strip()
        region = self.var_region.get().strip() or "in"
        if not (api_key and api_secret):
            messagebox.showinfo(
                "Tuya credentials needed",
                "Enter the Access ID and Access secret from your Tuya IoT cloud "
                "project, then try again.",
                parent=self.root,
            )
            return

        self._busy("Asking Tuya for your devices...")

        def work() -> None:
            try:
                devices = discovery.fetch_cloud_devices(api_key, api_secret, region)
            except Exception as exc:  # noqa: BLE001 - surfaced to the user verbatim
                self._post(lambda: self._fetch_failed(str(exc)))
                return
            self._post(lambda: self._fetch_succeeded(devices))

        self._run_bg(work)

    def _fetch_failed(self, message: str) -> None:
        self._done("Could not fetch devices.")
        messagebox.showerror("Tuya", message, parent=self.root)

    def _fetch_succeeded(self, devices: list[dict]) -> None:
        if not devices:
            self._done("The linked Tuya account has no devices.")
            return

        # Prefer lighting devices; category "dj" is Tuya's code for a bulb.
        lights = [d for d in devices if d.get("category") == "dj"] or devices
        chosen = lights[0] if len(lights) == 1 else self._choose_device(lights)
        if chosen is None:
            self._done("Cancelled.")
            return

        self.var_device_id.set(chosen["id"])
        self.var_local_key.set(chosen["key"])
        self._done(f"Got the key for {chosen['name']}. Locating it on the network...")

        def work() -> None:
            try:
                matches = discovery.match_devices([chosen], discovery.sweep())
            except Exception as exc:  # noqa: BLE001
                self._post(lambda: self._done(f"Key saved, but the scan failed: {exc}"))
                return

            def apply() -> None:
                if matches:
                    match = matches[0]
                    self.var_ip.set(match["ip"])
                    self.var_version.set(str(match["version"]))
                    self._done(
                        f"Found {match['name']} at {match['ip']} "
                        f"(protocol v{match['version']})."
                    )
                else:
                    self._done(
                        "Got the key, but the bulb did not answer on this network."
                    )

            self._post(apply)

        self._run_bg(work)

    def _choose_device(self, devices: list[dict]) -> dict | None:
        """Modal picker used when the account has more than one light."""
        dialog = tk.Toplevel(self.root)
        dialog.title("Choose a bulb")
        dialog.transient(self.root)
        dialog.resizable(False, False)
        dialog.grab_set()

        ttk.Label(dialog, text="Which device should this control?").pack(
            padx=PAD, pady=(PAD, PAD // 2), anchor="w"
        )
        listbox = tk.Listbox(dialog, width=52, height=min(8, len(devices)))
        for device in devices:
            state = "online" if device.get("online") else "offline"
            listbox.insert("end", f"{device['name']}  ({state})")
        listbox.selection_set(0)
        listbox.pack(padx=PAD, fill="both", expand=True)

        result: dict = {}

        def accept() -> None:
            selection = listbox.curselection()
            if selection:
                result["device"] = devices[selection[0]]
            dialog.destroy()

        buttons = ttk.Frame(dialog)
        buttons.pack(padx=PAD, pady=PAD, anchor="e")
        ttk.Button(buttons, text="Cancel", command=dialog.destroy).pack(side="left")
        ttk.Button(buttons, text="Use this one", command=accept).pack(
            side="left", padx=(PAD // 2, 0)
        )

        self.root.wait_window(dialog)
        return result.get("device")

    def on_test(self) -> None:
        config = self._bulb_config()
        if not config.configured:
            messagebox.showinfo(
                "Not configured",
                "Fill in the device ID, local key and address first.",
                parent=self.root,
            )
            return

        self._busy("Connecting to the bulb...")

        def work() -> None:
            try:
                controller = BulbController(config, timeout=3, retries=1).connect()
            except BulbError as exc:
                self._post(lambda: self._test_failed(str(exc)))
                return
            try:
                version = controller.version
                controller.on()
                # Flash the primaries so success is visible in the room, not
                # just in a dialog box.
                for rgb in ((255, 0, 0), (0, 255, 0), (0, 0, 255)):
                    controller.set_rgb(rgb)
                    time.sleep(0.45)
                controller.set_white(80, 50)
            except BulbError as exc:
                self._post(lambda: self._test_failed(str(exc)))
                return
            finally:
                controller.close()

            def apply() -> None:
                self.var_version.set(str(version))
                self._done(f"Connected using protocol v{version}. The bulb flashed.")
                messagebox.showinfo(
                    "Success",
                    f"Connected to the bulb at {config.ip} using protocol "
                    f"v{version}.\n\nIt should have flashed red, green and blue.",
                    parent=self.root,
                )

            self._post(apply)

        self._run_bg(work)

    def _test_failed(self, message: str) -> None:
        self._done("Could not reach the bulb.")
        messagebox.showerror("Connection failed", message, parent=self.root)

    # ------------------------------------------------------------------ save

    def _bulb_config(self) -> BulbConfig:
        raw_version = self.var_version.get().strip().lower()
        version = None if raw_version in ("", "auto") else float(raw_version)
        return BulbConfig(
            device_id=self.var_device_id.get().strip(),
            local_key=self.var_local_key.get().strip(),
            ip=self.var_ip.get().strip(),
            version=version,
        )

    def _selected_monitor(self) -> int:
        label = self.var_monitor.get()
        for text, monitor in zip(self.monitor_labels, self.monitors):
            if text == label:
                return monitor.index
        return self.config.sync.monitor

    def on_save(self) -> None:
        self.config.bulb = self._bulb_config()
        self.config.cloud.api_key = self.var_api_key.get().strip()
        self.config.cloud.api_secret = self.var_api_secret.get().strip()
        self.config.cloud.region = self.var_region.get().strip() or "in"

        prefs = self.config.sync
        prefs.monitor = self._selected_monitor()
        prefs.mode = self.var_mode.get()
        try:
            prefs.fps = float(self.var_fps.get())
            prefs.alpha = float(self.var_alpha.get())
            prefs.threshold = float(self.var_threshold.get())
            prefs.stride = int(self.var_stride.get())
        except (tk.TclError, ValueError):
            messagebox.showerror(
                "Invalid value",
                "Updates, smoothing, threshold and sampling must all be numbers.",
                parent=self.root,
            )
            return
        prefs.brightness_follow = bool(self.var_brightness.get())

        try:
            path = save_app_config(self.config)
        except OSError as exc:
            messagebox.showerror(
                "Could not save", f"Writing settings failed:\n\n{exc}", parent=self.root
            )
            return

        try:
            startup.set_enabled(bool(self.var_startup.get()))
        except OSError as exc:
            messagebox.showwarning(
                "Startup",
                f"Settings were saved, but the startup entry could not be "
                f"changed:\n\n{exc}",
                parent=self.root,
            )

        self.saved = True
        logging.getLogger("wipro_lights").info("Settings saved to %s", path)
        self.root.destroy()

    def run(self) -> bool:
        """Show the window. Returns True if the user saved."""
        self.root.update_idletasks()
        # Centre on the primary display rather than the top-left corner.
        width, height = self.root.winfo_width(), self.root.winfo_height()
        x = (self.root.winfo_screenwidth() - width) // 2
        y = (self.root.winfo_screenheight() - height) // 3
        self.root.geometry(f"+{max(0, x)}+{max(0, y)}")
        self.root.mainloop()
        return self.saved


def run_settings_window() -> bool:
    return SettingsWindow().run()
