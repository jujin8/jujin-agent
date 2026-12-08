#!/usr/bin/env python3
"""Internal Maven dependency audit for the whole reactor.

Checks:
  1. every internal import has a direct dependency in the required scope;
  2. every declared internal dependency is used at least once;
  3. test scope is not used to satisfy main-source imports.

The match is class-level (package + public type filename), not package-prefix
level, so split packages such as market/account/storage do not misattribute
owners.
"""
from __future__ import annotations

import collections
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NS = "{http://maven.apache.org/POM/4.0.0}"
PROJECTS = ("jujin-engine", "jujin-local", "jujin-cloud", "jujin-bff")
JAVA_IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?([\w.]+)(\.\*)?\s*;", re.M)
JAVA_PACKAGE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.M)


def text(root: ET.Element, tag: str) -> str:
    node = root.find(NS + tag)
    return node.text.strip() if node is not None and node.text else ""


def discover() -> dict[str, dict]:
    modules: dict[str, dict] = {}
    for project in PROJECTS:
        poms = ([(ROOT / project / "pom.xml")] if project == "jujin-bff"
                else list((ROOT / project).glob("*/pom.xml")))
        for pom_path in poms:
            root = ET.parse(pom_path).getroot()
            artifact = text(root, "artifactId")
            if not artifact:
                continue
            deps: list[tuple[str, str]] = []
            deps_node = root.find(NS + "dependencies")
            if deps_node is not None:
                for dep in deps_node.findall(NS + "dependency"):
                    group = dep.findtext(NS + "groupId", "").strip()
                    aid = dep.findtext(NS + "artifactId", "").strip()
                    scope = dep.findtext(NS + "scope", "compile").strip() or "compile"
                    if group == "com.jujin8.freeway" and aid.startswith("jujin-") and aid != "jujin-agent":
                        deps.append((aid, scope))
            modules[artifact] = {"path": pom_path.parent, "deps": deps}
    return modules


def java_files(path: Path, layer: str) -> list[Path]:
    return list((path / "src" / layer / "java").rglob("*.java"))


def class_model(modules: dict[str, dict]) -> tuple[dict[str, str], dict[str, set[str]], set[str]]:
    fqn_owner: dict[str, str] = {}
    package_owners: dict[str, set[str]] = collections.defaultdict(set)
    all_fqns: set[str] = set()
    for artifact, info in modules.items():
        for file in java_files(info["path"], "main"):
            source = file.read_text(encoding="utf-8", errors="ignore")
            match = JAVA_PACKAGE.search(source)
            if not match:
                continue
            package = match.group(1)
            fqn = package + "." + file.stem
            fqn_owner.setdefault(fqn, artifact)
            package_owners[package].add(artifact)
            all_fqns.add(fqn)
    return fqn_owner, package_owners, all_fqns


def imported_owners(source: str, artifact: str, fqn_owner: dict[str, str],
                    package_owners: dict[str, set[str]]) -> set[str]:
    owners: set[str] = set()
    for match in JAVA_IMPORT.finditer(source):
        name, wildcard = match.group(1), bool(match.group(2))
        if wildcard:
            candidates = package_owners.get(name, set()) - {artifact}
            if len(candidates) == 1:
                owners.update(candidates)
            elif candidates:
                # Split package: a wildcard import can address any owner. Treat
                # it as satisfying the dependency if at least one owner is
                # declared; the explicit class map handles the rest.
                owners.update(candidates)
        else:
            owner = fqn_owner.get(name)
            if owner and owner != artifact:
                owners.add(owner)
    return owners


def package_set(path: Path) -> set[str]:
    packages: set[str] = set()
    for file in list((path / "src/main/java").rglob("*.java")) + list((path / "src/test/java").rglob("*.java")):
        match = JAVA_PACKAGE.search(file.read_text(encoding="utf-8", errors="ignore"))
        if match:
            packages.add(match.group(1))
    return packages


def simple_class_names(module_path: Path) -> set[str]:
    return {file.stem for file in java_files(module_path, "main")}


def main() -> int:
    modules = discover()
    fqn_owner, package_owners, _ = class_model(modules)
    errors: list[str] = []
    warnings: list[str] = []

    for artifact, info in sorted(modules.items()):
        path = info["path"]
        main_files = java_files(path, "main")
        test_files = java_files(path, "test")
        if not main_files and not test_files:
            continue
        main_src = "\n".join(f.read_text(encoding="utf-8", errors="ignore") for f in main_files)
        test_src = "\n".join(f.read_text(encoding="utf-8", errors="ignore") for f in test_files)
        all_src = main_src + "\n" + test_src
        compile_deps = {a for a, s in info["deps"] if s != "test"}
        test_deps = {a for a, s in info["deps"] if s == "test"}
        used_main = imported_owners(main_src, artifact, fqn_owner, package_owners)
        used_test = imported_owners(test_src, artifact, fqn_owner, package_owners)
        all_declared = compile_deps | test_deps

        # Extra coverage for same-package split modules: if a dependency owns
        # the same package, a simple class-name reference is sufficient.
        own_packages = package_set(path)
        fqns_by_dep: dict[str, list[str]] = collections.defaultdict(list)
        for fqn, owner in fqn_owner.items():
            if owner != artifact:
                fqns_by_dep[owner].append(fqn)
        for dep in all_declared:
            dep_path = modules.get(dep, {}).get("path")
            if dep_path is None:
                continue
            same_pkg = own_packages & package_set(dep_path)
            dep_classes = simple_class_names(dep_path)
            for source_set in (main_src, test_src):
                pass
            if same_pkg:
                pattern = re.compile(r"\b(" + "|".join(map(re.escape, sorted(dep_classes))) + r")\b") if dep_classes else None
                if pattern and pattern.search(all_src):
                    (used_main if pattern.search(main_src) else used_test).add(dep)
            for fqn in fqns_by_dep.get(dep, []):
                if fqn in all_src:
                    (used_main if fqn in main_src else used_test).add(dep)

        for owner in sorted(used_main - compile_deps):
            errors.append(f"{artifact}: main imports {owner}, but no compile-scope direct dependency")
        for owner in sorted(used_test - compile_deps - test_deps):
            errors.append(f"{artifact}: test imports {owner}, but no compile/test-scope direct dependency")

        for dep, scope in sorted(info["deps"]):
            if dep == artifact:
                continue
            if dep not in modules:
                errors.append(f"{artifact}: internal dependency {dep} is not a reactor module")
                continue
            used = dep in used_main or dep in used_test
            if not used:
                errors.append(f"{artifact}: declared internal dependency {dep} ({scope}) is unused")

    if warnings:
        for warning in warnings:
            print("⚠ " + warning)
    if errors:
        print("❌ internal dependency boundary failed")
        for error in errors:
            print("   " + error)
        print(f"   modules={len(modules)}")
        return 1
    print(f"✅ internal dependencies honest across {len(modules)} modules")
    return 0


if __name__ == "__main__":
    sys.exit(main())
