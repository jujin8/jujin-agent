# jujin-engine

Embeddable library project. It contains the single business execution core shared by
`jujin-local` and `jujin-cloud`.

Phase 0 status: skeleton only.

Hard boundary:

```text
jujin-engine !-> jujin-local / jujin-cloud / jujin-bff
```

Engine must not own a production `main()`, local/cloud launcher, HTTP server,
database pool, migration runner, TUI, WebUI, Docker image, or distribution.
Third-party libraries are allowed; the rule is about inter-project dependencies
and application lifecycle ownership.
