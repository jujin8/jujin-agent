# jujin-local

Local application host. It depends on `jujin-engine` and owns:

```text
local-market    local collectors, local caches, local market wiring
local-storage   SQLite, filesystem and object-storage primitives
local-adapters  domain-specific filesystem adapters for engine ports:
               diagnosis/memory/profile/content/quant/market/site/session
local-http       local HTTP/API boundary: route composition, filters,
                setup/settings handlers/services and OpenAPI
local-app       AgentApp, bootstrap, lifecycle, WebUI packaging, distribution
local-cli       `jujin` / TUI client
```

Entrypoints:

```text
com.jujin.agent.local.AgentApp
com.jujin.agent.cli.TuiMain
```

Local runtime may use SQLite and local files. It must not depend on
`jujin-cloud` or `jujin-bff`.
