#!/usr/bin/env python3
"""Contract guard: contracts are valid JSON and internal spec mirrors route snapshot."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

def load(rel):
    return json.loads((ROOT / rel).read_text(encoding="utf-8"))

internal = load("contracts/agent-internal.openapi.json")
external = load("contracts/external-app.openapi.json")
snapshot = load("docs/openapi.json")

assert internal.get("openapi") == "3.1.0", "agent-internal.openapi.json must be 3.1.0"
assert external.get("openapi") == "3.1.0", "external-app.openapi.json must be 3.1.0"
assert internal.get("paths"), "agent internal contract has no paths"
assert external.get("paths"), "external app contract has no paths"
assert internal == snapshot, (
    "contracts/agent-internal.openapi.json 与 docs/openapi.json 不一致；"
    "更新路由后请同步 contracts，再 review diff"
)
print("✅ contracts guard passed: internal/external OpenAPI 3.1.0 valid and internal mirrors route snapshot")
