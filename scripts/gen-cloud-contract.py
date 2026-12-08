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


def build() -> dict:
    paths: dict[str, dict] = {}
    for method, path in sorted(cloud_routes(), key=lambda item: (item[1], item[0])):
        op = {
            "operationId": operation_id(method, path),
            "summary": "Cloud internal route (generated from Route declarations)",
            "tags": [path.split("/")[3] if len(path.split("/")) > 3 else "internal"],
            "responses": {
                "200": {
                    "description": "成功",
                    "content": {"application/json": {"schema": {"type": "object"}}},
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
            "version": "0.1.12",
            "description": "由 CloudClientHttpModule + CloudInternalHttpModule 的真实 Route 声明生成。"
            "路径和方法是代码事实；schema 当前为通用模型，按域补 DTO 后继续收紧。",
        },
        "paths": paths,
        "components": {
            "schemas": {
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
