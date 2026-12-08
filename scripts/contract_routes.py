#!/usr/bin/env python3
"""Route inventory helpers shared by contract generation and validation."""
from __future__ import annotations

import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CLOUD_ROUTE_FILES = (
    ROOT / "jujin-cloud/cloud-http/src/main/java/com/jujin/agent/cloud/http/CloudClientHttpModule.java",
    ROOT / "jujin-cloud/cloud-http/src/main/java/com/jujin/agent/cloud/http/CloudInternalHttpModule.java",
)
BFF_ROUTE_FILE = ROOT / "jujin-bff/src/main/java/com/jujin/bff/http/BffRoutes.java"
HTTP_METHODS = {"get", "post", "put", "delete", "patch"}


def cloud_routes() -> set[tuple[str, str]]:
    routes: set[tuple[str, str]] = set()
    pattern = re.compile(r'Route\.(get|post|put|delete|patch)\(\s*"([^"]+)"')
    for path in CLOUD_ROUTE_FILES:
        for match in pattern.finditer(path.read_text(encoding="utf-8")):
            routes.add((match.group(1).upper(), match.group(2)))
    return routes


def bff_routes() -> set[tuple[str, str]]:
    text = BFF_ROUTE_FILE.read_text(encoding="utf-8")
    pattern = re.compile(r'new\s+Entry\(\s*"([A-Z]+)"\s*,\s*"([^"]+)"\s*\)')
    return {(match.group(1), match.group(2)) for match in pattern.finditer(text)}


def spec_operations(spec: dict) -> set[tuple[str, str]]:
    operations: set[tuple[str, str]] = set()
    for path, item in spec.get("paths", {}).items():
        for method in item:
            if method.lower() in HTTP_METHODS:
                operations.add((method.upper(), path))
    return operations


def load_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))
