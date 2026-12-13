"""Probe OpenAI chat auth using .env keys; prints lengths/status only (no secrets)."""

from __future__ import annotations

import os
import sys
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[2]


def load_dotenv(path: Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.is_file():
        return out
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        out[key.strip()] = value.strip().strip('"').strip("'")
    return out


def main() -> int:
    env = load_dotenv(ROOT / ".env")
    key = (os.environ.get("CRAFTPILOT_CHAT_API_KEY")
           or os.environ.get("CRAFTPILOT_OPENAI_API_KEY")
           or env.get("CRAFTPILOT_CHAT_API_KEY")
           or env.get("CRAFTPILOT_OPENAI_API_KEY")
           or "")
    print("key_len", len(key))
    print("key_prefix", (key[:7] + "...") if key else None)
    print("sys_has_chat", bool(os.environ.get("CRAFTPILOT_CHAT_API_KEY")))
    print("sys_has_openai", bool(os.environ.get("CRAFTPILOT_OPENAI_API_KEY")))
    print("dotenv_has_chat", "CRAFTPILOT_CHAT_API_KEY" in env)
    print("dotenv_has_openai", "CRAFTPILOT_OPENAI_API_KEY" in env)
    if not key:
        print("status", "NO_KEY")
        return 2
    response = httpx.post(
        "https://api.openai.com/v1/chat/completions",
        headers={"Authorization": f"Bearer {key}"},
        json={"model": "gpt-4o-mini", "messages": [{"role": "user", "content": "ping"}],
              "max_tokens": 5, "temperature": 0.1},
        timeout=30.0,
    )
    print("status", response.status_code)
    print("error_code", (response.json() if response.headers.get("content-type", "").startswith("application/json")
                         else {}).get("error", {}).get("code") if response.status_code >= 400 else None)
    return 0 if response.status_code < 400 else 1


if __name__ == "__main__":
    sys.exit(main())
