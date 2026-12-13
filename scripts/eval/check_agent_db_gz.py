#!/usr/bin/env python3
"""Self-check: each agent-db ``*.json.gz`` array length matches ``_tables.txt``."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from agent_db_io import convert_plain_json_dir, verify_agent_db


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dirs", nargs="+", type=Path, help="agent-db directories to verify")
    parser.add_argument("--convert", action="store_true",
                        help="gzip plain *.json first, then verify")
    args = parser.parse_args()
    for directory in args.dirs:
        if args.convert:
            counts = convert_plain_json_dir(directory)
            print(f"converted+ok {directory}: {counts}")
        else:
            counts = verify_agent_db(directory)
            print(f"ok {directory}: {counts}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:  # noqa: BLE001 — CLI surface
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1) from None
