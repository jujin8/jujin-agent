# contracts

Contract source of truth shared by `jujin-bff` and `jujin-cloud`, plus the
generated local-app snapshot used by WebUI/TUI checks.

```text
local-app.openapi.json       local /api snapshot, generated from local route table
cloud-internal.openapi.json  cloud /internal/v1 operations, generated from Route declarations
external-app.openapi.json    BFF external /bff/v1 + health/readiness surface
events/                      reserved for SSE/event schemas
```

Validation:

```bash
python3 scripts/check-contracts.py
python3 scripts/gen-cloud-contract.py   # regenerate cloud route inventory after route changes
```

Rules:

- route paths/methods are code facts; never hand-maintain a second cloud route list;
- BFF external contract must match `BffRoutes.DOCUMENTED`;
- local contract must match `docs/openapi.json`;
- internal contract changes require contract compatibility tests;
- BFF must not depend on Cloud/engine source or database schema;
- do not share engine DTO jars across deployment boundaries.
