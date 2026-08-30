"""Local network control for a Wipro (Tuya) Wi-Fi smart bulb.

The Wipro Next Smart Home app is a rebranded Tuya app, so the bulb speaks the
standard Tuya LAN protocol. Everything here talks to it directly over WiFi
rather than through Tuya's cloud, which keeps round-trips at ~20-50ms instead
of several hundred - the difference between screen sync feeling live or laggy.
"""

__version__ = "0.1.0"
