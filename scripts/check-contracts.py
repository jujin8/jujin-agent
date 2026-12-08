#!/usr/bin/env python3
"""Contract guard: validate all three contract surfaces against their real owners."""
from __future__ import annotations

import sys
from pathlib import Path

from contract_routes import ROOT, bff_routes, cloud_routes, load_json, spec_operations

failures: list[str] = []


def check_spec(name: str, expected_ops: set[tuple[str, str]]) -> dict:
    path = ROOT / "contracts" / name
    spec = load_json(path)
    if spec.get("openapi") != "3.1.0":
        failures.append(f"{name}: openapi 必须为 3.1.0")
    operations = spec_operations(spec)
    missing = expected_ops - operations
    extra = operations - expected_ops
    if missing:
        failures.append(f"{name}: 契约缺少操作 " + ", ".join(f"{m} {p}" for m, p in sorted(missing)))
    if extra:
        failures.append(f"{name}: 契约多于代码 " + ", ".join(f"{m} {p}" for m, p in sorted(extra)))
    return spec


local = load_json(ROOT / "contracts/local-app.openapi.json")
docs = load_json(ROOT / "docs/openapi.json")
if local != docs:
    failures.append("contracts/local-app.openapi.json 与 docs/openapi.json 不一致；先更新 local OpenAPI 快照")

cloud_expected = cloud_routes()
cloud = check_spec("cloud-internal.openapi.json", cloud_expected)
bff_expected = bff_routes()
bff = check_spec("external-app.openapi.json", bff_expected)

if failures:
    print("❌ contracts guard failed")
    for failure in failures:
        print("   " + failure)
    print("   Cloud 契约更新：python3 scripts/gen-cloud-contract.py")
    sys.exit(1)

print(
    "✅ contracts guard passed: "
    f"local={len(local.get('paths', {}))} paths, "
    f"cloud-internal={len(cloud_expected)} operations, "
    f"external-app={len(bff_expected)} operations"
)
