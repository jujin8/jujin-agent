#!/usr/bin/env python3
"""只读盘点旧 BFF 文件和 cloud 文件对象；不连接数据库、不修改任何文件。

用法示例：
  python3 scripts/inventory-legacy-data.py
  python3 scripts/inventory-legacy-data.py --bff-dir /srv/bff/data \
      --object-root /mnt/jujin/objects
  python3 scripts/inventory-legacy-data.py --json > /tmp/legacy-inventory.json

默认只检查常见路径；部署上的实际路径请用 --bff-dir / --object-root 指定。
输出不包含用户名、accountId、token、金额明细或文件内容。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

BFF_FILES = {
    "users": "users.properties",
    "wallet": "wallet.properties",
    "bills": "bills.properties",
    "topups": "topups.properties",
    "refresh": "refresh-tokens.properties",
}


def default_bff_dirs() -> list[Path]:
    out = []
    for key in ("BFF_DATA_DIR", "JJ_BFF_DATA_DIR"):
        value = os.environ.get(key)
        if value:
            out.append(Path(value).expanduser())
    out.append(Path.home() / ".jujin-bff")
    return unique_paths(out)


def default_object_roots() -> list[Path]:
    out = []
    for key in ("JJ_OBJECT_ROOT", "AGENT_OBJECT_ROOT"):
        value = os.environ.get(key)
        if value:
            out.append(Path(value).expanduser())
    out.extend([Path("/mnt/jujin/objects"), Path("/data/jujin/objects")])
    return unique_paths(out)


def unique_paths(paths: list[Path]) -> list[Path]:
    seen = set()
    out = []
    for path in paths:
        key = str(path.absolute())
        if key not in seen:
            seen.add(key)
            out.append(path)
    return out


def read_properties(path: Path) -> dict[str, str]:
    """读取 Java Properties 的 key=value 形态；只用于计数，不展开复杂转义。"""
    props: dict[str, str] = {}
    try:
        with path.open("r", encoding="utf-8", errors="replace") as stream:
            for raw in stream:
                line = raw.strip()
                if not line or line.startswith("#") or line.startswith("!"):
                    continue
                index = -1
                for i, ch in enumerate(line):
                    if ch in "=:":
                        index = i
                        break
                if index < 0:
                    continue
                props[line[:index].strip()] = line[index + 1:].strip()
    except OSError:
        raise
    return props


def int_prop(props: dict[str, str], key: str, fallback: int = 0) -> int:
    try:
        return int(props.get(key, str(fallback)).strip())
    except ValueError:
        return fallback


def file_info(path: Path) -> dict:
    stat = path.stat()
    return {
        "provided": True,
        "path": str(path),
        "bytes": stat.st_size,
        "modifiedAt": stat.st_mtime,
    }


def inspect_bff_file(path: Path, kind: str) -> dict:
    if not path.is_file():
        return {"provided": False, "path": str(path)}
    info = file_info(path)
    try:
        props = read_properties(path)
        if kind == "users":
            declared = int_prop(props, "users")
            actual = sum(1 for k in props if k.startswith("user.") and k.endswith(".username"))
            info["count"] = max(declared, actual)
        elif kind == "wallet":
            accounts = int_prop(props, "accounts")
            tx = 0
            for key, value in props.items():
                if key.startswith("account.") and key.endswith(".tx.count"):
                    try:
                        tx += int(value)
                    except ValueError:
                        pass
            info["count"] = accounts
            info["transactions"] = tx
        elif kind == "bills":
            info["count"] = int_prop(props, "bills")
        elif kind == "topups":
            info["count"] = int_prop(props, "topups")
        elif kind == "refresh":
            info["count"] = sum(1 for k in props if k.startswith("token.") and k.endswith(".userId"))
        info["parseError"] = None
    except OSError as exc:
        info["parseError"] = f"{type(exc).__name__}: {exc}"
    return info


def inspect_bff_dir(root: Path) -> dict:
    result = {"path": str(root), "exists": root.is_dir(), "files": {}}
    if not root.is_dir():
        return result
    for kind, name in BFF_FILES.items():
        try:
            result["files"][kind] = inspect_bff_file(root / name, kind)
        except OSError as exc:
            result["files"][kind] = {
                "provided": (root / name).is_file(),
                "path": str(root / name),
                "parseError": f"{type(exc).__name__}: {exc}",
            }
    result["hasAnyFile"] = any(
        item.get("provided") for item in result["files"].values()
    )
    return result


def inspect_object_root(root: Path) -> dict:
    result = {
        "path": str(root),
        "exists": root.is_dir(),
        "buckets": {},
        "metaFiles": 0,
        "trashFiles": 0,
        "totalObjects": 0,
        "totalBytes": 0,
    }
    if not root.is_dir():
        return result
    try:
        entries = sorted(root.iterdir(), key=lambda p: p.name)
    except OSError as exc:
        result["error"] = f"{type(exc).__name__}: {exc}"
        return result

    for entry in entries:
        try:
            if entry.name == ".meta":
                result["metaFiles"] = count_files(entry)
                continue
            if entry.name == ".trash":
                result["trashFiles"] = count_files(entry)
                continue
            if entry.name.startswith(".") or not entry.is_dir():
                continue
            objects = 0
            bytes_total = 0
            for path in walk_files(entry):
                if path.name.endswith(".tmp"):
                    continue
                try:
                    objects += 1
                    bytes_total += path.stat().st_size
                except OSError:
                    continue
            result["buckets"][entry.name] = {"objects": objects, "bytes": bytes_total}
            result["totalObjects"] += objects
            result["totalBytes"] += bytes_total
        except OSError as exc:
            result["buckets"][entry.name] = {
                "objects": 0, "bytes": 0,
                "error": f"{type(exc).__name__}: {exc}",
            }
    return result


def walk_files(root: Path):
    for current, dirs, files in os.walk(root, followlinks=False):
        dirs[:] = [d for d in dirs if not d.startswith(".")]
        for name in files:
            if name.startswith("."):
                continue
            yield Path(current) / name


def count_files(root: Path) -> int:
    if not root.is_dir():
        return 0
    return sum(1 for path in walk_files(root) if not path.name.endswith(".tmp"))


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bff-dir", action="append", default=[],
                        help="旧 BFF 数据目录，可重复；默认检查 BFF_DATA_DIR/~/.jujin-bff")
    parser.add_argument("--object-root", action="append", default=[],
                        help="旧 cloud 文件对象根，可重复；默认检查环境变量和常见挂载点")
    parser.add_argument("--json", action="store_true", help="输出 JSON")
    args = parser.parse_args(argv)

    bff_dirs = unique_paths([Path(p).expanduser() for p in args.bff_dir]) \
        if args.bff_dir else default_bff_dirs()
    object_roots = unique_paths([Path(p).expanduser() for p in args.object_root]) \
        if args.object_root else default_object_roots()

    bff = [inspect_bff_dir(path) for path in bff_dirs]
    objects = [inspect_object_root(path) for path in object_roots]
    found = any(item.get("hasAnyFile") for item in bff) or any(
        item.get("totalObjects", 0) > 0 or item.get("metaFiles", 0) > 0
        or item.get("trashFiles", 0) > 0 for item in objects
    )
    report = {"bff": bff, "objects": objects, "foundLegacyData": found}

    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print("旧数据只读盘点（不会修改任何文件）")
        print("\nBFF 文件:")
        for item in bff:
            print(f"  {item['path']}  exists={item['exists']}")
            for kind, info in item["files"].items():
                if not info.get("provided"):
                    continue
                extra = f" count={info.get('count', '?')}"
                if "transactions" in info:
                    extra += f" transactions={info['transactions']}"
                if info.get("parseError"):
                    extra += f" parseError={info['parseError']}"
                print(f"    {BFF_FILES[kind]}: bytes={info.get('bytes', '?')}{extra}")
        print("\nCloud 文件对象:")
        for item in objects:
            print(f"  {item['path']}  exists={item['exists']}")
            if not item.get("exists"):
                continue
            if item.get("error"):
                print(f"    error={item['error']}")
                continue
            print(f"    objects={item['totalObjects']} bytes={item['totalBytes']} "
                  f"meta={item['metaFiles']} trash={item['trashFiles']}")
            for bucket, stats in item["buckets"].items():
                print(f"      {bucket}: objects={stats['objects']} bytes={stats['bytes']}")
        print(f"\n结论: {'发现旧数据，需要迁移/清理' if found else '未发现旧数据'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
