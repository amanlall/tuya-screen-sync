"""Launcher used as the PyInstaller entry point.

A module inside the package cannot be the entry script, because its relative
imports only resolve when the package is imported rather than run directly.
"""

import sys

from wipro_lights.app import main

if __name__ == "__main__":
    sys.exit(main())
