"""Grabbing pixels off the screen, fast.

Two backends, because the obvious one is slow. GDI capture via mss costs
~50ms for a 2880x1800 display, which would eat half the frame budget at 10fps.
Windows' DXGI Desktop Duplication API (via dxcam) does the same job in well
under a millisecond, so it is preferred when available and mss remains the
always-works fallback.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass

import mss
import numpy as np

BACKENDS = ("auto", "dxcam", "mss")

# dxcam hands out one camera object per output and complains if asked twice,
# so cameras are cached here for the life of the process rather than being
# tied to a ScreenCapturer that the tray app may recreate on every restart.
_dxcam_cameras: dict[int, object] = {}
_dxcam_lock = threading.Lock()


@dataclass(frozen=True)
class MonitorInfo:
    index: int
    width: int
    height: int
    left: int
    top: int

    def __str__(self) -> str:
        return f"[{self.index}] {self.width}x{self.height} at ({self.left}, {self.top})"


def _mss_session() -> mss.base.MSSBase:
    # mss.mss is deprecated in 10.x in favour of mss.MSS.
    factory = getattr(mss, "MSS", None) or mss.mss
    return factory()


class ScreenCapturer:
    """Captures a downsampled RGB array from one monitor.

    Monitor indices follow mss convention: 1 is the first physical display.
    Index 0 (the virtual desktop bounding box) is deliberately never offered -
    with a display at a negative offset that box is mostly empty space, which
    would wash out any colour reading taken from it.
    """

    def __init__(self, monitor: int = 1, stride: int = 8, backend: str = "auto") -> None:
        if backend not in BACKENDS:
            raise ValueError(f"backend must be one of {BACKENDS}, got {backend!r}")
        self.monitor = monitor
        # Sampling every Nth pixel rather than resizing keeps extraction cheap;
        # a few tens of thousands of pixels is ample to pick one colour.
        self.stride = max(1, stride)
        self.requested_backend = backend
        self.active_backend = "mss"
        self._camera = None
        self._last_frame: np.ndarray | None = None
        # mss objects cannot be shared between threads, and the tray app runs
        # its loop on a background thread, so each thread gets its own.
        self._local = threading.local()
        self._resolve_backend()

    # ------------------------------------------------------------------- mss

    @property
    def _sct(self) -> mss.base.MSSBase:
        if not hasattr(self._local, "sct"):
            self._local.sct = _mss_session()
        return self._local.sct

    def list_monitors(self) -> list[MonitorInfo]:
        return [
            MonitorInfo(i, m["width"], m["height"], m["left"], m["top"])
            for i, m in enumerate(self._sct.monitors)
            if i > 0
        ]

    def default_monitor(self) -> int:
        """The primary display, which sits at the origin of the virtual desktop."""
        for info in self.list_monitors():
            if info.left == 0 and info.top == 0:
                return info.index
        return 1

    # ----------------------------------------------------------------- dxcam

    def _resolve_backend(self) -> None:
        if self.requested_backend == "mss":
            return
        camera = self._make_camera()
        if camera is not None:
            self._camera = camera
            self.active_backend = "dxcam"
        elif self.requested_backend == "dxcam":
            raise RuntimeError(
                "dxcam backend requested but unavailable. Install it with "
                "`pip install dxcam`, or use --capture mss."
            )

    def _make_camera(self):
        """Create (or reuse) the dxcam camera for this monitor, or None."""
        try:
            import dxcam
        except ImportError:
            return None

        output_idx = max(0, self.monitor - 1)
        with _dxcam_lock:
            if output_idx in _dxcam_cameras:
                return _dxcam_cameras[output_idx]
            try:
                # BGRA is dxcam's native format. Asking for RGB makes it route
                # the conversion through OpenCV, which we do not want to depend
                # on when numpy can reverse the channels for free.
                camera = dxcam.create(output_idx=output_idx, output_color="BGRA")
            except Exception:  # noqa: BLE001 - any failure means fall back to mss
                return None
            if camera is None:
                return None
            _dxcam_cameras[output_idx] = camera
            return camera

    # --------------------------------------------------------------- capture

    @staticmethod
    def _to_rgb(buffer: np.ndarray, stride: int) -> np.ndarray:
        """BGRA buffer -> contiguous downsampled RGB array."""
        return np.ascontiguousarray(buffer[::stride, ::stride, :3][:, :, ::-1])

    def _grab_dxcam(self) -> np.ndarray | None:
        frame = self._camera.grab()  # type: ignore[union-attr]
        if frame is None:
            # DXGI returns nothing when the desktop has not changed since the
            # last call. Nothing changed means the colour has not changed, so
            # replaying the previous frame is exactly right.
            return self._last_frame
        return self._to_rgb(frame, self.stride)

    def _grab_mss(self) -> np.ndarray:
        monitors = self._sct.monitors
        if not 0 < self.monitor < len(monitors):
            raise ValueError(
                f"monitor {self.monitor} not available; "
                f"valid indices are 1..{len(monitors) - 1}"
            )
        raw = self._sct.grab(monitors[self.monitor])
        return self._to_rgb(np.asarray(raw), self.stride)

    def grab(self) -> np.ndarray:
        """Capture the configured monitor as a downsampled (H, W, 3) RGB array."""
        if self.active_backend == "dxcam":
            try:
                frame = self._grab_dxcam()
            except Exception:  # noqa: BLE001
                # A failing accelerator should degrade, not crash the sync loop.
                self.active_backend = "mss"
                self._camera = None
                frame = None
            if frame is not None:
                self._last_frame = frame
                return frame
            if self.active_backend == "dxcam":
                # No cached frame yet: fall through to mss for this one grab so
                # the caller always gets real pixels back.
                frame = self._grab_mss()
                self._last_frame = frame
                return frame

        frame = self._grab_mss()
        self._last_frame = frame
        return frame

    def close(self) -> None:
        if hasattr(self._local, "sct"):
            self._local.sct.close()
            del self._local.sct
        # dxcam cameras are intentionally left in the module cache; recreating
        # them is expensive and dxcam only permits one per output anyway.
