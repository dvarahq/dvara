# dvara-rate-limiting

The in-process token-bucket limiter and the per-workspace limit resolver. The module registers
three beans through Spring Boot auto-configuration, and each one stands down when the application
or another module registers its own.

- A rate limiter that counts requests and tokens per key, per minute.
- A concurrent stream limiter that counts open streams per workspace.
- A resolver that reads a workspace's own limits, which replace the per-key defaults for that
  workspace.

## Classes

| Class | What it does |
|---|---|
| `InProcessRateLimiter` | Two token buckets per key, one for requests and one for tokens, each refilling continuously at its per-minute rate. It fails open: an error while admitting a request lets the request through, an error while settling token usage after a response skips the correction, and both increment `gateway_rate_limit_errors_total` |
| `InProcessConcurrentStreamLimiter` | Counts open streams per workspace against a limit the caller passes. A limit of 0 or less is not enforced |
| `MetadataWorkspaceRateLimitResolver` | Reads a workspace's limits from `WorkspaceRateLimitsRepository` when it holds a row for that workspace, otherwise from the `rate-limit.requests-per-minute` and `rate-limit.tokens-per-minute` keys in `Workspace.metadata`. A value that is not a positive whole number is logged and ignored. Results are cached |
| `InProcessRateLimiterAutoConfiguration` | Registers the `RateLimiter` and `ConcurrentStreamLimiter` beans when none is present. It runs last, so a limiter registered elsewhere already exists when it checks |
| `WorkspaceRateLimitResolverAutoConfiguration` | Registers the `WorkspaceRateLimitResolver` when none is present. With no `WorkspaceRepository` bean it registers one that returns no override |

## Settings

| Key | Default | Meaning |
|---|---|---|
| `dvara.llm-gateway.rate-limit.enabled` | `false` | turns the rate limiter on |
| `dvara.llm-gateway.rate-limit.per-key.requests-per-minute` | `100` | requests per key per minute. `0` means not enforced, and a negative value fails at startup |
| `dvara.llm-gateway.rate-limit.per-key.tokens-per-minute` | `100000` | tokens per key per minute. `0` and negative values behave as for requests |
| `dvara.llm-gateway.rate-limit.per-key.requests-burst` | `0` | bucket capacity, which is how many requests an idle key can send at once. `0` or less means the same as `requests-per-minute` |
| `dvara.llm-gateway.rate-limit.per-key.tokens-burst` | `0` | the same for tokens. `0` or less means the same as `tokens-per-minute` |
| `dvara.llm-gateway.rate-limit.override-cache-ttl-seconds` | `5` | how long `MetadataWorkspaceRateLimitResolver` caches a workspace's limits |

The defaults are the `@Value` defaults in the two auto-configurations. When a workspace's own limit
differs from the default, its burst equals that limit. The concurrent stream limiter reads no
setting from this module.

## Limits are per process

Every count is held in the JVM. Each gateway instance counts on its own, so N instances behind a
load balancer admit N times the configured rate and N times the stream limit. Turning on the rate
limiter logs a warning saying so. To share a count across instances, register your own
`RateLimiter` or `ConcurrentStreamLimiter` bean, and the in-process one is not registered.

With the default burst, which equals the rate, an idle key can spend its whole bucket at once and
then gets a minute of refill, so within one minute it can be admitted close to twice its
per-minute rate. This is a token bucket, not a sliding window, which would refuse that burst.
