#!/usr/bin/env python3
"""Generate cloud-internal.openapi.json from the real Cloud HTTP route declarations."""
from __future__ import annotations

import json
import re
from pathlib import Path

from contract_routes import ROOT, cloud_routes

OUT = ROOT / "contracts/cloud-internal.openapi.json"


def operation_id(method: str, path: str) -> str:
    return re.sub(r"[^a-zA-Z0-9]+", "_", f"{method}_{path}").strip("_").lower()


def parameters(path: str) -> list[dict]:
    return [
        {"name": name, "in": "path", "required": True, "schema": {"type": "string"}}
        for name in re.findall(r"\{([^}/]+)\}", path)
    ]


STORAGE_STATS_PATH = "/internal/v1/metrics/storage"

# metrics 域与 local 共用同一组 handler/DTO（engine-http-handlers MetricsViews），
# 所以直接从 local 快照复用组件定义，不在 Python 里再手写一份字段表。
METRICS_SCHEMA_MAP = {
    ("GET", "/internal/v1/metrics"): "SystemReport",
    ("GET", "/internal/v1/metrics/llm"): "LlmReport",
    ("GET", "/internal/v1/metrics/debate"): "DebateReport",
    ("GET", "/internal/v1/metrics/invalidation"): "InvalidationReport",
    ("GET", "/internal/v1/metrics/tool-freshness"): "ToolFreshnessReport",
    ("GET", STORAGE_STATS_PATH): "StorageStatsView",
}


def _refs(node) -> list[str]:
    found: list[str] = []
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str) and ref.startswith("#/components/schemas/"):
            found.append(ref.rsplit("/", 1)[1])
        for value in node.values():
            found.extend(_refs(value))
    elif isinstance(node, list):
        for value in node:
            found.extend(_refs(value))
    return found


def local_metric_schemas() -> dict:
    """从 local OpenAPI 快照复制 metrics 组件及其传递依赖。"""
    local = json.loads((ROOT / "docs/openapi.json").read_text(encoding="utf-8"))
    source = local.get("components", {}).get("schemas", {})
    out: dict = {}

    def take(name: str) -> None:
        if name in out:
            return
        if name not in source:
            raise SystemExit(f"local OpenAPI 缺少 metrics 组件 {name}")
        out[name] = source[name]
        for ref in _refs(source[name]):
            take(ref)

    for name in METRICS_SCHEMA_MAP.values():
        if name == "StorageStatsView":
            continue
        take(name)
    return out


def storage_stats_schemas() -> dict:
    """按域建模：存储统计是第一个显式 200 schema（其余 cloud 路由仍是通用 object）。"""
    count = {"type": "integer", "format": "int64"}
    text = {"type": "string"}
    nullable_text = {"type": ["string", "null"]}
    return {
        "StorageDatasetStats": {
            "type": "object",
            "required": ["dataset", "activeIngestId", "activeRows", "totalRows", "ingestCount"],
            "properties": {
                "dataset": text,
                "dataVersion": nullable_text,
                "activeIngestId": count,
                "activeRows": count,
                "totalRows": count,
                "ingestCount": count,
            },
        },
        "StorageBucketStats": {
            "type": "object",
            "required": ["bucket", "objects", "bytes", "limitBytes", "usedPercent"],
            "properties": {
                "bucket": text,
                "objects": count,
                "bytes": count,
                "limitBytes": count,
                "usedPercent": {"type": "number", "format": "double"},
            },
        },
        "StorageObjectTypeStats": {
            "type": "object",
            "required": ["contentType", "objects", "rawBytes", "storedBytes"],
            "properties": {
                "contentType": text,
                "objects": count,
                "rawBytes": count,
                "storedBytes": count,
            },
        },
        "StorageStatsView": {
            "type": "object",
            "required": [
                "generatedAt", "datasets", "barPartitionCount", "barDefaultRows",
                "objectCount", "objectBytes", "objectArchiveCount", "objectArchiveBytes",
                "objectTotalCount", "objectTotalBytes", "objectStoredBytes",
                "objectArchiveStoredBytes", "objectOversized", "objectArchiveOversized",
                "objectBackend", "objectCorrupt", "objectMissingMetadata",
                "objectOrphanMetadata", "objectBuckets", "objectTypes",
            ],
            "properties": {
                "generatedAt": {"type": "string", "format": "date-time"},
                "datasets": {
                    "type": "array",
                    "items": {"$ref": "#/components/schemas/StorageDatasetStats"},
                },
                "barPartitionCount": count,
                "barDefaultRows": count,
                "objectCount": count,
                "objectBytes": count,
                "objectArchiveCount": count,
                "objectArchiveBytes": count,
                "objectTotalCount": count,
                "objectTotalBytes": count,
                "objectStoredBytes": count,
                "objectArchiveStoredBytes": count,
                "objectOversized": count,
                "objectArchiveOversized": count,
                "objectBackend": text,
                "objectCorrupt": count,
                "objectMissingMetadata": count,
                "objectOrphanMetadata": count,
                "objectBuckets": {
                    "type": "array",
                    "items": {"$ref": "#/components/schemas/StorageBucketStats"},
                },
                "objectTypes": {
                    "type": "array",
                    "items": {"$ref": "#/components/schemas/StorageObjectTypeStats"},
                },
            },
        },
    }


def build() -> dict:
    paths: dict[str, dict] = {}
    for method, path in sorted(cloud_routes(), key=lambda item: (item[1], item[0])):
        ref = METRICS_SCHEMA_MAP.get((method.upper(), path))
        schema = ({"$ref": f"#/components/schemas/{ref}"}
                  if ref else {"type": "object"})
        op = {
            "operationId": operation_id(method, path),
            "summary": "Cloud internal route (generated from Route declarations)",
            "tags": [path.split("/")[3] if len(path.split("/")) > 3 else "internal"],
            "responses": {
                "200": {
                    "description": "成功",
                    "content": {"application/json": {"schema": schema}},
                },
                "default": {
                    "description": "错误响应",
                    "content": {
                        "application/json": {
                            "schema": {"$ref": "#/components/schemas/ErrorBody"}
                        }
                    },
                },
            },
        }
        params = parameters(path)
        if params:
            op["parameters"] = params
        paths.setdefault(path, {})[method.lower()] = op
    return {
        "openapi": "3.1.0",
        "info": {
            "title": "jujin-cloud internal API",
            "version": "0.2.1",
            "description": "由 CloudClientHttpModule + CloudInternalHttpModule 的真实 Route 声明生成。"
            "路径和方法是代码事实；metrics 域（含 storage stats）已按域建模，其余仍为通用 object，按域补 DTO 后继续收紧。",
        },
        "paths": paths,
        "components": {
            "schemas": {
                **local_metric_schemas(),
                **storage_stats_schemas(),
                "ErrorBody": {
                    "type": "object",
                    "required": ["error"],
                    "properties": {
                        "error": {"type": "string"},
                        "code": {"type": "string"},
                        "details": {"type": "object"},
                    },
                }
            }
        },
        "x-generated-from": [
            "jujin-cloud/cloud-http/src/main/java/com/jujin/agent/cloud/http/CloudClientHttpModule.java",
            "jujin-cloud/cloud-http/src/main/java/com/jujin/agent/cloud/http/CloudInternalHttpModule.java",
        ],
    }


def main() -> None:
    OUT.write_text(json.dumps(build(), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"✅ generated {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
