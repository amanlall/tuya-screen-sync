"""Finding Tuya devices on the local network, and working out which is which.

Tuya devices announce themselves over UDP broadcast, which is what tinytuya's
own scanner listens for - but Windows Firewall drops those by default unless an
inbound rule exists, so discovery appears to find nothing while the devices are
perfectly reachable. Connecting to TCP 6668 directly sidesteps that entirely
and needs no credentials.
"""

from __future__ import annotations

import socket
from concurrent.futures import ThreadPoolExecutor

TUYA_PORT = 6668


def local_ip() -> str:
    """This machine's LAN address, according to the routing table."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(0.5)
        try:
            sock.connect(("8.8.8.8", 80))
            return sock.getsockname()[0]
        except OSError:
            return "127.0.0.1"


def local_subnet() -> str:
    """The first three octets of the local address, e.g. "192.168.1"."""
    return ".".join(local_ip().split(".")[:3])


def port_open(host: str, port: int = TUYA_PORT, timeout: float = 1.0) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(timeout)
        return sock.connect_ex((host, port)) == 0


def sweep(subnet: str | None = None, timeout: float = 1.0) -> list[str]:
    """Addresses on the local /24 accepting Tuya connections."""
    base = subnet or local_subnet()

    def check(host_part: int) -> str | None:
        address = f"{base}.{host_part}"
        return address if port_open(address, TUYA_PORT, timeout) else None

    with ThreadPoolExecutor(max_workers=128) as pool:
        return [ip for ip in pool.map(check, range(1, 255)) if ip]


def match_devices(devices: list[dict], addresses: list[str]) -> list[dict]:
    """Pair each device's local key with the address it actually decrypts.

    The Tuya cloud knows a device's id and key but not its LAN address, because
    the address it reports is the router's public IP. A local key only decrypts
    its own device, so trying each key against each responding address
    identifies them unambiguously - and establishes the protocol version at the
    same time.
    """
    # Imported here to keep this module free of a circular dependency: bulb
    # imports config, and callers of discovery often import both.
    from .bulb import DP_COLOUR, DP_MODE, BulbController, BulbError
    from .config import BulbConfig

    matches: list[dict] = []
    unclaimed = list(addresses)

    for device in devices:
        device_id, key = device.get("id"), device.get("key")
        if not device_id or not key:
            continue
        for address in list(unclaimed):
            config = BulbConfig(
                device_id=device_id, local_key=key, ip=address, version=None
            )
            try:
                controller = BulbController(config, timeout=1.5, retries=1).connect()
            except BulbError:
                continue
            try:
                dps = controller.status().get("dps", {})
            except BulbError:
                dps = {}
            version = controller.version
            controller.close()

            matches.append(
                {
                    "name": device.get("name", "?"),
                    "id": device_id,
                    "key": key,
                    "ip": address,
                    "version": version,
                    # A colour bulb exposes a work mode and a colour datapoint;
                    # a plug or white-only fitting does not.
                    "colour": DP_COLOUR in dps
                    or dps.get(DP_MODE) in ("white", "colour", "scene", "music"),
                }
            )
            unclaimed.remove(address)
            break

    return matches


def fetch_cloud_devices(api_key: str, api_secret: str, region: str) -> list[dict]:
    """Device ids and local keys for every device on the linked Tuya account.

    Goes straight to the associated-users endpoint rather than tinytuya's
    wizard flow, which first resolves the account via a device id supplied by
    hand - a step that fails with a bare "permission deny" if that id is even
    slightly wrong.
    """
    import contextlib
    import io

    import tinytuya

    with contextlib.redirect_stdout(io.StringIO()):
        cloud = tinytuya.Cloud(
            apiRegion=region, apiKey=api_key, apiSecret=api_secret, apiDeviceID=""
        )
        if not getattr(cloud, "token", None):
            raise RuntimeError(
                "Could not sign in to Tuya. Check the Access ID, secret and region."
            )
        response = cloud.cloudrequest("/v1.0/iot-01/associated-users/devices")

    if not (isinstance(response, dict) and response.get("success")):
        message = ""
        if isinstance(response, dict):
            message = f" ({response.get('code')}: {response.get('msg')})"
        raise RuntimeError(f"Tuya rejected the device request{message}")

    return [
        {
            "name": d.get("name", ""),
            "id": d.get("id", ""),
            "key": d.get("local_key", ""),
            "category": d.get("category", ""),
            "online": d.get("online", False),
        }
        for d in response["result"]["devices"]
    ]
