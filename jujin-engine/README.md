# jujin-engine

Embeddable business library shared by `jujin-local` and `jujin-cloud`.

Current module groups:

```text
foundation     engine-model, engine-config, engine-runtime, engine-session,
               engine-effects, engine-indicators, engine-ports
domain         engine-account, engine-ledger, engine-content, engine-market,
               engine-llm, engine-quant, engine-judgment, engine-assess,
               engine-harness, engine-memory, engine-abilities
http/composition engine-http-support, engine-composition, engine-http-handlers
test support   engine-testkit
```

Hard boundary:

```text
jujin-engine !-> jujin-local / jujin-cloud / jujin-bff
```

Engine must not own a production `main()`, local/cloud launcher, HTTP server,
database pool, migration runner, TUI, WebUI, Docker image, or distribution.
Third-party libraries are allowed; the rule is about inter-project dependencies
and application lifecycle ownership.

Known migration debt is tracked by the responsibility-boundary audit: a small
number of file-backed stores remain in engine modules and should move behind
ports or local adapters. Engine no longer reads the deployment profile directly.
