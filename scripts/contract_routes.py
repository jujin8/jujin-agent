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
BFF_PROXY_ROUTE_FILE = ROOT / "jujin-bff/src/main/java/com/jujin/bff/http/BffProxyRoutes.java"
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


def _proxy_entries(text: str, name: str) -> set[tuple[str, str]]:
    match = re.search(
        rf'List<Entry>\s+{name}\s*=\s*List\.of\((.*?)\n\s*\);', text, re.S
    )
    if not match:
        return set()
    return {
        (hit.group(1), hit.group(2))
        for hit in re.finditer(r'new\s+Entry\(\s*"([A-Z]+)"\s*,\s*"([^"]+)"\s*\)',
                               match.group(1))
    }


def bff_proxy_routes() -> tuple[set[tuple[str, str]], set[tuple[str, str]]]:
    """BFF 代理白名单：ALLOWED / DENIED（路径是 Agent 侧 /internal/v1 模板）。"""
    text = BFF_PROXY_ROUTE_FILE.read_text(encoding="utf-8")
    return _proxy_entries(text, "ALLOWED"), _proxy_entries(text, "DENIED")


def spec_operations(spec: dict) -> set[tuple[str, str]]:
    operations: set[tuple[str, str]] = set()
    for path, item in spec.get("paths", {}).items():
        for method in item:
            if method.lower() in HTTP_METHODS:
                operations.add((method.upper(), path))
    return operations


def load_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))
