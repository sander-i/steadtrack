#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Entry point for the SteadTrack remote AI executor."""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from steadtrack_ai_executor.cli import main  # noqa: E402

if __name__ == "__main__":
    raise SystemExit(main())
