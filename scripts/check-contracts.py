#!/usr/bin/env python3
"""Contract guard: validate all three contract surfaces against their real owners."""
from __future__ import annotations

import sys
from pathlib import Path

from contract_routes import (
    ROOT, bff_proxy_routes, bff_routes, cloud_routes, load_json, spec_operations,
)

failures: list[str] = []


def _schema_refs(node):
    refs = []
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str) and ref.startswith("#/components/schemas/"):
            refs.append(ref.rsplit("/", 1)[1])
        for value in node.values():
            refs.extend(_schema_refs(value))
    elif isinstance(node, list):
        for value in node:
            refs.extend(_schema_refs(value))
    return refs


def check_schema_refs(name: str, spec: dict) -> None:
    schemas = set(spec.get("components", {}).get("schemas", {}))
    dangling = sorted(set(_schema_refs(spec)) - schemas)
    for target in dangling:
        failures.append(f"{name}: 悬空 schema $ref: {target}")


def bare_success_schemas(spec: dict) -> list[str]:
    """成功响应不得再用裸 object（未建模）；应绑定命名 schema 或具体结构。"""
    bad: list[str] = []
    for path, item in spec.get("paths", {}).items():
        for method, op in item.items():
            if method.lower() not in ("get", "post", "put", "delete", "patch"):
                continue
            for code, resp in (op.get("responses") or {}).items():
                if not str(code).startswith("2"):
                    continue
                for media, content in ((resp or {}).get("content") or {}).items():
                    schema = (content or {}).get("schema") or {}
                    if schema == {"type": "object"} or (
                        schema.get("type") == "object"
                        and "properties" not in schema
                        and "additionalProperties" not in schema
                        and "$ref" not in schema
                    ):
                        bad.append(f"{method.upper()} {path} {code} {media}")
    return bad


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
    check_schema_refs(name, spec)
    return spec


local = load_json(ROOT / "contracts/local-app.openapi.json")
docs = load_json(ROOT / "docs/openapi.json")
check_schema_refs("local-app.openapi.json", local)
if local != docs:
    failures.append("contracts/local-app.openapi.json 与 docs/openapi.json 不一致；先更新 local OpenAPI 快照")

cloud_expected = cloud_routes()
cloud = check_spec("cloud-internal.openapi.json", cloud_expected)
for bad in bare_success_schemas(cloud):
    failures.append(f"cloud-internal.openapi.json: 成功响应仍是通用 object: {bad}")
bff_expected = bff_routes()
bff = check_spec("external-app.openapi.json", bff_expected)

# BFF 代理白名单：deny-by-default 的唯一可达面必须真实存在，且 ALLOWED/DENIED 不相交。
bff_allow, bff_deny = bff_proxy_routes()
if not bff_allow or not bff_deny:
    failures.append("BffProxyRoutes: 解析不到 ALLOWED/DENIED（白名单守卫等于没跑）")
overlap = bff_allow & bff_deny
if overlap:
    failures.append("BffProxyRoutes: ALLOWED 与 DENIED 有交集 " + ", ".join(
        f"{m} {p}" for m, p in sorted(overlap)))
unknown = (bff_allow | bff_deny) - cloud_expected
if unknown:
    failures.append("BffProxyRoutes: 白名单包含 cloud-internal 不存在的路由 " + ", ".join(
        f"{m} {p}" for m, p in sorted(unknown)))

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
    f"external-app={len(bff_expected)} operations, "
    f"bff-proxy=allow {len(bff_allow)} / deny {len(bff_deny)}"
)
