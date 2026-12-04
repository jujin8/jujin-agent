# contracts

Contract source of truth shared by `jujin-bff` and `jujin-cloud`.

Current files:

```text
external-app.openapi.json   BFF external contract
agent-internal.openapi.json route snapshot mirrored from docs/openapi.json
events/                     reserved
```

Rules:

- BFF and Cloud generate/validate against the same OpenAPI spec;
- do not share engine DTO jars across deployment boundaries;
- internal API changes require contract compatibility tests;
- BFF must not depend on Cloud/engine source or database schema.
