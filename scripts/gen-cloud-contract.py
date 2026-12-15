#!/usr/bin/env python3
"""Generate cloud-internal.openapi.json from the real Cloud HTTP route declarations."""
from __future__ import annotations

import copy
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


def storage_stats_schemas() -> dict:
    """cloud-only 存储统计 schema（其余路由由 local 同 handler 组件复用 + 少量自定义）。"""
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


LOCAL_OPERATION_ALIASES = {
    # Cloud 用 GET 暴露同一个 BatchDiagnosisStatus handler；local 契约登记为 POST。
    ("GET", "/internal/v1/analysis/batch/status"):
        ("POST", "/api/analysis/batch/status"),
}

CUSTOM_CLOUD_SCHEMAS = {
    "ChatStreamRequest": {
        "type": "object",
        "required": ["message"],
        "properties": {
            "message": {"type": "string"},
            "sessionId": {"type": "string"},
        },
    },
    "BillingAmount": {
        "type": "object",
        "required": ["amount", "currency", "priceVersion"],
        "properties": {
            "amount": {"type": "string"},
            "currency": {"type": "string"},
            "priceVersion": {"type": "string"},
        },
    },
    "BillingUsage": {
        "type": "object",
        "required": ["inputTokens", "outputTokens", "cacheCreationTokens", "cacheReadTokens"],
        "properties": {
            "inputTokens": {"type": "integer", "format": "int64"},
            "outputTokens": {"type": "integer", "format": "int64"},
            "cacheCreationTokens": {"type": "integer", "format": "int64"},
            "cacheReadTokens": {"type": "integer", "format": "int64"},
        },
    },
    "BillingUsageLine": {
        "type": "object",
        "required": ["model", "inputTokens", "outputTokens",
                     "cacheCreationTokens", "cacheReadTokens"],
        "properties": {
            "model": {"type": "string"},
            "inputTokens": {"type": "integer", "format": "int64"},
            "outputTokens": {"type": "integer", "format": "int64"},
            "cacheCreationTokens": {"type": "integer", "format": "int64"},
            "cacheReadTokens": {"type": "integer", "format": "int64"},
        },
    },
    "TurnBillView": {
        "type": "object",
        "required": ["turnId", "billing"],
        "properties": {
            "turnId": {"type": "string"},
            "billing": {"$ref": "#/components/schemas/BillingAmount"},
            "usage": {"$ref": "#/components/schemas/BillingUsage"},
            "usageByModel": {
                "type": "array",
                "items": {"$ref": "#/components/schemas/BillingUsageLine"},
            },
        },
    },
}


def local_operation(local: dict, method: str, path: str) -> dict | None:
    alias = LOCAL_OPERATION_ALIASES.get((method.upper(), path))
    if alias:
        lm, lp = alias
        return local.get("paths", {}).get(lp, {}).get(lm.lower())
    if not path.startswith("/internal/v1/"):
        return None
    local_path = "/api/" + path[len("/internal/v1/"):]
    return local.get("paths", {}).get(local_path, {}).get(method.lower())


def error_response() -> dict:
    return {
        "description": "错误响应",
        "content": {
            "application/json": {
                "schema": {"$ref": "#/components/schemas/ErrorBody"}
            }
        },
    }


def custom_operation(method: str, path: str, operation_id: str, tags: list[str]) -> dict | None:
    if (method.upper(), path) == ("GET", STORAGE_STATS_PATH):
        return {
            "operationId": operation_id,
            "summary": "Cloud 存储统计（dataset/bars 分区/对象存储）",
            "tags": tags,
            "responses": {
                "200": {
                    "description": "成功",
                    "content": {"application/json": {
                        "schema": {"$ref": "#/components/schemas/StorageStatsView"}
                    }},
                },
                "default": error_response(),
            },
        }
    if (method.upper(), path) == ("POST", "/internal/v1/chat/stream"):
        return {
            "operationId": operation_id,
            "summary": "BFF → Agent 单请求流式聊天（SSE）",
            "tags": tags,
            "requestBody": {
                "required": True,
                "content": {"application/json": {
                    "schema": {"$ref": "#/components/schemas/ChatStreamRequest"}
                }},
            },
            "responses": {
                "200": {
                    "description": "SSE stream",
                    "content": {"text/event-stream": {"schema": {"type": "string"}}},
                },
                "400": error_response(),
                "409": error_response(),
                "426": error_response(),
                "default": error_response(),
            },
        }
    if (method.upper(), path) == ("GET", "/internal/v1/billing/turns/{sessionId}/{turnId}"):
        return {
            "operationId": operation_id,
            "summary": "按 turnId 读取已落盘 turn_bill",
            "tags": tags,
            "parameters": parameters(path),
            "responses": {
                "200": {
                    "description": "turn_bill 事件数据",
                    "content": {"application/json": {
                        "schema": {"$ref": "#/components/schemas/TurnBillView"}
                    }},
                },
                "400": error_response(),
                "404": error_response(),
                "default": error_response(),
            },
        }
    return None


def build() -> dict:
    local = json.loads((ROOT / "docs/openapi.json").read_text(encoding="utf-8"))
    local_schemas = local.get("components", {}).get("schemas", {})
    used_local_schemas: dict = {}

    def take_local(name: str) -> None:
        if name == "ErrorBody" or name in used_local_schemas:
            return
        if name not in local_schemas:
            raise SystemExit(f"local OpenAPI 缺少组件 {name}")
        schema = copy.deepcopy(local_schemas[name])
        used_local_schemas[name] = schema
        for ref in _refs(schema):
            take_local(ref)

    paths: dict[str, dict] = {}
    modeled = 0
    generic = []
    for method, path in sorted(cloud_routes(), key=lambda item: (item[1], item[0])):
        op_id = operation_id(method, path)
        tags = [path.split("/")[3] if len(path.split("/")) > 3 else "internal"]
        local_op = local_operation(local, method, path)
        if local_op is not None:
            op = {
                "operationId": op_id,
                "summary": local_op.get("summary", "Cloud internal route"),
                "tags": tags,
            }
            params = copy.deepcopy(local_op.get("parameters"))
            if params:
                op["parameters"] = params
            elif path_parameters := parameters(path):
                op["parameters"] = path_parameters
            if "requestBody" in local_op:
                op["requestBody"] = copy.deepcopy(local_op["requestBody"])
            responses = copy.deepcopy(local_op.get("responses") or {
                "200": {"description": "成功",
                        "content": {"application/json": {"schema": {"type": "object"}}}},
                "default": error_response(),
            })
            op["responses"] = responses
            for ref in _refs(responses):
                take_local(ref)
            for ref in _refs(op.get("requestBody", {})):
                take_local(ref)
            modeled += 1
        else:
            op = custom_operation(method, path, op_id, tags)
            if op is None:
                generic.append(f"{method} {path}")
                op = {
                    "operationId": op_id,
                    "summary": "Cloud internal route (generated from Route declarations)",
                    "tags": tags,
                    "responses": {
                        "200": {
                            "description": "成功",
                            "content": {"application/json": {"schema": {"type": "object"}}},
                        },
                        "default": error_response(),
                    },
                }
            else:
                modeled += 1
            if not op.get("parameters"):
                params = parameters(path)
                if params:
                    op["parameters"] = params
        paths.setdefault(path, {})[method.lower()] = op
    if generic:
        raise SystemExit("存在未建模的 cloud 路由: " + ", ".join(sorted(generic)))

    schemas = {
        **used_local_schemas,
        **{k: v for k, v in storage_stats_schemas().items() if k not in used_local_schemas},
        **{k: v for k, v in CUSTOM_CLOUD_SCHEMAS.items() if k not in used_local_schemas},
        "ErrorBody": {
            "type": "object",
            "required": ["error"],
            "properties": {
                "error": {"type": "string"},
                "code": {"type": "string"},
                "details": {"type": "object"},
            },
        },
    }
    return {
        "openapi": "3.1.0",
        "info": {
            "title": "jujin-cloud internal API",
            "version": "0.2.1",
            "description": "由 CloudClientHttpModule + CloudInternalHttpModule 的真实 Route 声明生成。"
            f"路径和方法是代码事实；{modeled} 条操作均已绑定命名 schema（多数复用 local OpenAPI 同 handler 组件，"
            "cloud-only 端点单独定义）。",
        },
        "paths": paths,
        "components": {"schemas": schemas},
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
