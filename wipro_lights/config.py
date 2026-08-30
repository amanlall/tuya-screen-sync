"""Loading and validating the bulb's connection settings."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv

PROJECT_ROOT = Path(__file__).resolve().parent.parent
ENV_PATH = PROJECT_ROOT / ".env"

VALID_VERSIONS = (3.1, 3.2, 3.3, 3.4, 3.5)


class ConfigError(RuntimeError):
    """Raised when the .env is missing or incomplete."""


@dataclass(frozen=True)
class BulbConfig:
    device_id: str
    local_key: str
    ip: str
    # None means "probe for it" - see BulbController.connect().
    version: float | None

    @property
    def version_label(self) -> str:
        return "auto" if self.version is None else str(self.version)


def _parse_version(raw: str) -> float | None:
    raw = (raw or "auto").strip().lower()
    if raw in ("", "auto"):
        return None
    try:
        value = float(raw)
    except ValueError as exc:
        raise ConfigError(
            f"BULB_VERSION must be one of {VALID_VERSIONS} or 'auto', got {raw!r}"
        ) from exc
    if value not in VALID_VERSIONS:
        raise ConfigError(
            f"BULB_VERSION must be one of {VALID_VERSIONS} or 'auto', got {value}"
        )
    return value


def load_config() -> BulbConfig:
    """Read the bulb credentials from .env (or the real environment)."""
    load_dotenv(ENV_PATH)

    device_id = os.getenv("BULB_DEVICE_ID", "").strip()
    local_key = os.getenv("BULB_LOCAL_KEY", "").strip()
    ip = os.getenv("BULB_IP", "").strip()

    missing = [
        name
        for name, value in (
            ("BULB_DEVICE_ID", device_id),
            ("BULB_LOCAL_KEY", local_key),
            ("BULB_IP", ip),
        )
        if not value
    ]
    if missing:
        hint = (
            f"Missing {', '.join(missing)}.\n\n"
            f"Expected a .env file at: {ENV_PATH}\n"
            "Copy .env.example to .env and fill it in - see the Phase 0 section\n"
            "of README.md for how to obtain the device id and local key."
        )
        raise ConfigError(hint)

    return BulbConfig(
        device_id=device_id,
        local_key=local_key,
        ip=ip,
        version=_parse_version(os.getenv("BULB_VERSION", "auto")),
    )
