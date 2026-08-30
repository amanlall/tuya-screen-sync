"""Where settings live, and how they are loaded and saved.

An installed app cannot keep its configuration next to the executable: that
lands under Program Files or %LOCALAPPDATA%, which the app should not be
rewriting at runtime. Settings therefore live in %APPDATA%/WiproLights, which
is per-user, writable, and survives an upgrade or reinstall.

A .env in the project folder still wins when present, so working from a source
checkout behaves exactly as it did before.
"""

from __future__ import annotations

import json
import os
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path

from dotenv import load_dotenv

APP_NAME = "WiproLights"
VALID_VERSIONS = (3.1, 3.2, 3.3, 3.4, 3.5)


def _project_root() -> Path:
    # Under PyInstaller the package lives inside a bundle, so the useful
    # "project folder" is wherever the executable sits.
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent.parent


def _config_dir() -> Path:
    base = os.environ.get("APPDATA")
    return (Path(base) if base else Path.home() / ".config") / APP_NAME


PROJECT_ROOT = _project_root()
ENV_PATH = PROJECT_ROOT / ".env"
CONFIG_DIR = _config_dir()
CONFIG_PATH = CONFIG_DIR / "config.json"
LOG_PATH = CONFIG_DIR / "wipro-lights.log"


class ConfigError(RuntimeError):
    """Raised when the configuration is missing or incomplete."""


@dataclass(frozen=True)
class BulbConfig:
    device_id: str
    local_key: str
    ip: str
    version: float | None  # None means "probe for it" - see BulbController

    @property
    def version_label(self) -> str:
        return "auto" if self.version is None else str(self.version)

    @property
    def configured(self) -> bool:
        return bool(self.device_id and self.local_key and self.ip)


@dataclass
class SyncPrefs:
    """Mirrors SyncSettings, kept here to avoid a circular import.

    config is imported by bulb, which is imported by sync, so config cannot
    import sync's dataclass directly.
    """

    monitor: int = 1
    mode: str = "dominant"
    fps: float = 5.0
    alpha: float = 0.35
    threshold: float = 2.0
    stride: int = 8
    backend: str = "auto"
    brightness_follow: bool = False


@dataclass
class CloudPrefs:
    """Tuya developer credentials, kept so keys can be refetched.

    A local key is regenerated whenever the bulb is re-paired, so holding on to
    these lets the settings window fix that without a trip to the terminal.
    """

    api_key: str = ""
    api_secret: str = ""
    region: str = "in"

    @property
    def configured(self) -> bool:
        return bool(self.api_key and self.api_secret)


@dataclass
class AppConfig:
    bulb: BulbConfig = field(
        default_factory=lambda: BulbConfig("", "", "", None)
    )
    sync: SyncPrefs = field(default_factory=SyncPrefs)
    cloud: CloudPrefs = field(default_factory=CloudPrefs)
    # Whether sync was running when the app last exited, so login can restore it.
    sync_enabled: bool = True

    def to_dict(self) -> dict:
        return {
            "bulb": asdict(self.bulb),
            "sync": asdict(self.sync),
            "cloud": asdict(self.cloud),
            "sync_enabled": self.sync_enabled,
        }


def ensure_config_dir() -> Path:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    return CONFIG_DIR


def _parse_version(raw: object) -> float | None:
    if raw is None:
        return None
    text = str(raw).strip().lower()
    if text in ("", "auto", "none"):
        return None
    try:
        value = float(text)
    except ValueError as exc:
        raise ConfigError(
            f"protocol version must be one of {VALID_VERSIONS} or 'auto', got {raw!r}"
        ) from exc
    if value not in VALID_VERSIONS:
        raise ConfigError(
            f"protocol version must be one of {VALID_VERSIONS} or 'auto', got {value}"
        )
    return value


def _bulb_from_env() -> BulbConfig | None:
    """Read a .env from the project folder, if there is one.

    Only used when working from a source checkout; an installed app has no
    .env and falls through to the JSON config.
    """
    if not ENV_PATH.exists():
        return None
    load_dotenv(ENV_PATH, override=True)
    device_id = os.getenv("BULB_DEVICE_ID", "").strip()
    local_key = os.getenv("BULB_LOCAL_KEY", "").strip()
    ip = os.getenv("BULB_IP", "").strip()
    if not (device_id and local_key and ip):
        return None
    return BulbConfig(
        device_id=device_id,
        local_key=local_key,
        ip=ip,
        version=_parse_version(os.getenv("BULB_VERSION", "auto")),
    )


def load_app_config() -> AppConfig:
    """Load settings, preferring a project .env over the stored JSON."""
    config = AppConfig()

    if CONFIG_PATH.exists():
        try:
            # utf-8-sig, not utf-8: anything that writes this file with a byte
            # order mark - PowerShell's Set-Content, Notepad - would otherwise
            # make the parse fail and silently reset every setting.
            data = json.loads(CONFIG_PATH.read_text(encoding="utf-8-sig"))
        except (OSError, json.JSONDecodeError):
            # A corrupt config should not stop the app from starting; the
            # defaults are perfectly usable and saving will rewrite the file.
            data = {}
        bulb = data.get("bulb") or {}
        if bulb:
            config.bulb = BulbConfig(
                device_id=str(bulb.get("device_id", "")),
                local_key=str(bulb.get("local_key", "")),
                ip=str(bulb.get("ip", "")),
                version=_parse_version(bulb.get("version")),
            )
        for key, value in (data.get("sync") or {}).items():
            if hasattr(config.sync, key):
                setattr(config.sync, key, value)
        for key, value in (data.get("cloud") or {}).items():
            if hasattr(config.cloud, key):
                setattr(config.cloud, key, value)
        config.sync_enabled = bool(data.get("sync_enabled", True))

    from_env = _bulb_from_env()
    if from_env is not None:
        config.bulb = from_env

    return config


def save_app_config(config: AppConfig) -> Path:
    """Write settings to disk, atomically.

    A half-written config would be worse than none at all, so the new contents
    go to a temporary file that is then moved into place.
    """
    ensure_config_dir()
    temp = CONFIG_PATH.with_suffix(".json.tmp")
    temp.write_text(json.dumps(config.to_dict(), indent=2), encoding="utf-8")
    temp.replace(CONFIG_PATH)
    return CONFIG_PATH


def load_config() -> BulbConfig:
    """The bulb's connection settings, or a helpful error explaining what to do."""
    bulb = load_app_config().bulb
    if not bulb.configured:
        raise ConfigError(
            "The bulb is not configured yet.\n\n"
            f"Settings file: {CONFIG_PATH}\n"
            f"Project .env : {ENV_PATH}\n\n"
            "Fix it either way:\n"
            "  - open the app and choose Settings from the tray icon, or\n"
            "  - run `python -m tinytuya wizard` then `python -m wipro_lights setup`"
        )
    return bulb
