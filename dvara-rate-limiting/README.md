# dvara-rate-limiting

Rate limiting for the LLM gateway, counted inside the gateway process. The module provides:

- a **per-key rate limiter**: a token bucket for requests per minute and another for tokens per minute;
- a **concurrent stream limiter**: a count of open streams per workspace;
- a **per-workspace limit**: a workspace can override the default per-key limits, read from its stored
  limits or from its metadata.

## Classes

| Class | What it does |
| --- | --- |
| `InProcessRateLimiter` | Per-key token buckets (Bucket4j) for requests and tokens per minute, with optional burst capacity. Fails open if it errors. |
| `InProcessConcurrentStreamLimiter` | Counts open streams per workspace and refuses a new one once the workspace is at its limit. |
| `MetadataWorkspaceRateLimitResolver` | Finds a workspace's override: the typed limits store first, otherwise the `rate-limit.requests-per-minute` and `rate-limit.tokens-per-minute` keys in `Workspace.metadata`. Results are cached briefly. |
| `InProcessRateLimiterAutoConfiguration` | Registers the two in-process limiters, each only when no other `RateLimiter` or `ConcurrentStreamLimiter` bean is present. |
| `WorkspaceRateLimitResolverAutoConfiguration` | Registers the workspace resolver when no other is present. With no workspace store, every workspace uses the defaults. |

## Settings

| Property | Default | Meaning |
| --- | --- | --- |
| `dvara.llm-gateway.rate-limit.enabled` | `false` | Turns the per-key limiter on. |
| `dvara.llm-gateway.rate-limit.per-key.requests-per-minute` | `100` | Requests per minute per key. `0` means not enforced. |
| `dvara.llm-gateway.rate-limit.per-key.tokens-per-minute` | `100000` | Tokens per minute per key. `0` means not enforced. |
| `dvara.llm-gateway.rate-limit.per-key.requests-burst` | `0` | Request burst capacity. `0` means the same as the rate. |
| `dvara.llm-gateway.rate-limit.per-key.tokens-burst` | `0` | Token burst capacity. `0` means the same as the rate. |
| `dvara.llm-gateway.rate-limit.override-cache-ttl-seconds` | `5` | How long a workspace's override is cached. |

A workspace override that is not a positive whole number is logged and ignored, so the default applies.

## Limits are per process

Every count here is held in memory in one JVM. Each gateway instance counts on its own, so N replicas
behind a load balancer admit N times the configured rate, and the limiter logs a warning saying so
when it is enabled. To share counts across instances, register your own `RateLimiter` or
`ConcurrentStreamLimiter` bean; the in-process one stands down when another is present.
