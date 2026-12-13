"""Read / verify Agent DB eval exports (default: ``*.json.gz`` + ``_tables.txt``)."""

from __future__ import annotations

import gzip
import json
from pathlib import Path


def load_table(path: Path) -> list:
    """Load a table export: ``.json.gz`` (preferred) or legacy plain ``.json``."""
    data = path.read_bytes()
    if path.name.endswith(".json.gz"):
        data = gzip.decompress(data)
    rows = json.loads(data.decode("utf-8"))
    if not isinstance(rows, list):
        raise ValueError(f"expected JSON array in {path}")
    return rows


def read_manifest(dir_path: Path) -> list[tuple[str, int]]:
    manifest = dir_path / "_tables.txt"
    if not manifest.is_file():
        raise FileNotFoundError(f"agent-db missing _tables.txt: {dir_path}")
    entries: list[tuple[str, int]] = []
    for line in manifest.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        parts = line.split("\t")
        if len(parts) != 2:
            raise ValueError(f"_tables.txt line must be name\\tcount: {line!r}")
        entries.append((parts[0].strip(), int(parts[1].strip())))
    return entries


def verify_agent_db(dir_path: Path) -> dict[str, int]:
    """Ensure each manifest row count matches the JSON array length inside ``<table>.json.gz``."""
    dir_path = Path(dir_path)
    entries = read_manifest(dir_path)
    expected = {name: count for name, count in entries}
    for name, expected_n in entries:
        gz = dir_path / f"{name}.json.gz"
        plain = dir_path / f"{name}.json"
        if plain.exists():
            raise ValueError(f"agent-db must not keep plain JSON: {plain}")
        if not gz.is_file():
            raise FileNotFoundError(f"agent-db missing {gz.name}")
        actual = len(load_table(gz))
        if actual != expected_n:
            raise ValueError(f"{name} row count mismatch: gz={actual} manifest={expected_n}")
    for path in sorted(dir_path.iterdir()):
        if path.name == "_tables.txt":
            continue
        if not path.name.endswith(".json.gz"):
            raise ValueError(f"unexpected agent-db file (want *.json.gz only): {path.name}")
        table = path.name[: -len(".json.gz")]
        if table not in expected:
            raise ValueError(f"gz file not listed in _tables.txt: {path.name}")
    return expected


def convert_plain_json_dir(dir_path: Path) -> dict[str, int]:
    """Gzip each ``*.json`` in place, rewrite ``_tables.txt`` with counts, delete plain JSON."""
    dir_path = Path(dir_path)
    counts: dict[str, int] = {}
    for path in sorted(dir_path.glob("*.json")):
        rows = load_table(path)
        gz = path.with_name(path.name + ".gz")
        with gzip.open(gz, "wb") as out:
            out.write(json.dumps(rows, ensure_ascii=False, indent=2).encode("utf-8"))
            out.write(b"\n")
        counts[path.stem] = len(rows)
        path.unlink()
    # Keep TABLE order from prior manifest names when possible; else sorted.
    prior_names: list[str] = []
    manifest = dir_path / "_tables.txt"
    if manifest.is_file():
        for line in manifest.read_text(encoding="utf-8").splitlines():
            name = line.strip().split("\t")[0].strip() if line.strip() else ""
            if name and name in counts and name not in prior_names:
                prior_names.append(name)
    order = prior_names + [n for n in counts if n not in prior_names]
    body = "".join(f"{name}\t{counts[name]}\n" for name in order)
    manifest.write_text(body, encoding="utf-8")
    return verify_agent_db(dir_path)
