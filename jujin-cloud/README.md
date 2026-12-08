# jujin-cloud

Cloud application host. It depends on `jujin-engine` and is split into:

```text
cloud-core     PostgreSQL/object-storage/JWT/market adapters + shared composition
cloud-ops      offline SQLite/JSONL import and storage-ops CLIs
               (not loaded by cloud-http/cloud-runner)
cloud-http      CloudApp: internal JWT + /internal/v1/*; no durable loop
cloud-runner   CloudRunnerApp: durable run/job leases + handlers; no BFF routes
```

Current runner scope is the diagnosis job (`diagnosis.full`). Other long-running
job kinds must not be claimed in docs until a corresponding `CloudJobHandler` is
registered.

PostgreSQL is the runtime database; S3 or PostgreSQL object storage are the
supported object backends. Offline SQLite/JSONL import and storage-ops tools live
in `cloud-ops`; `cloud-http` and `cloud-runner` do not load the SQLite driver.
