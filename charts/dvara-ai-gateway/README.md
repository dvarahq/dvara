<!--
Copyright 2026 DVARA Labs, Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# dvara-ai-gateway Helm chart

This chart installs the open-source DVARA gateway on Kubernetes. The gateway reads one `gateway.yaml` file. It needs
no licence, no database and no control plane.

## Install

1. Make an API key. The command prints a `gw_...` key for your callers and a `sha256:...` hash for the gateway:

   ```bash
   docker run --rm ghcr.io/dvarahq/dvara-ai-gateway:1.45.0 --generate-key --name app --workspace default
   ```

2. Install the chart with the hash:

   ```bash
   helm install gateway charts/dvara-ai-gateway \
     --set secrets.values.DVARA_API_KEY_HASH=sha256:...
   ```

3. Check it:

   ```bash
   helm test gateway
   kubectl port-forward svc/gateway-dvara-ai-gateway 8080:8080
   curl http://localhost:8080/v1/chat/completions \
     -H "Authorization: Bearer gw_..." -H "Content-Type: application/json" \
     -d '{"model":"mock","messages":[{"role":"user","content":"hello"}]}'
   ```

The default `gateway.yaml` uses the built-in mock provider, so the call above answers without any provider account.

## Configuration

| Value | What it does |
|---|---|
| `config.gatewayYaml` | The `gateway.yaml` the gateway reads. `${VAR}` values are filled from the environment. |
| `config.existingConfigMap` | Use your own ConfigMap, with a `gateway.yaml` key, instead. |
| `secrets.values` | Environment variables the chart keeps in a Secret: `DVARA_API_KEY_HASH`, provider keys such as `OPENAI_API_KEY`, and `DVARA_ACTUATOR_METRICS_API_KEY`. |
| `secrets.existingSecret` | Use your own Secret instead. Every key in it becomes an environment variable. |
| `image.repository`, `image.tag` | The image. The tag defaults to the chart's `appVersion`. |
| `replicaCount` | The number of gateway pods when autoscaling is off. |
| `extraEnv` | More environment variables for the gateway container, as a list of `name` and `value`. |
| `service.type`, `service.port`, `service.annotations` | The Service in front of the pods. |
| `resources` | CPU and memory requests and limits. |
| `probes.readiness`, `probes.liveness` | The readiness and liveness probes. |
| `serviceAccount.create`, `serviceAccount.name`, `serviceAccount.annotations` | The pod's service account. |
| `podSecurityContext`, `securityContext` | The pod's and the container's security settings. They run as a non-root user with a read-only root file system. |
| `podAnnotations`, `podLabels`, `nodeSelector`, `tolerations`, `affinity` | Where and how the pods are scheduled. |
| `jvmOptions` | JVM flags, such as the heap, passed in `JDK_JAVA_OPTIONS`. |
| `autoscaling.*` | A HorizontalPodAutoscaler on CPU. |
| `ingress.*` | An Ingress. |
| `httpRoute.*` | A Gateway API HTTPRoute. |
| `metrics.podAnnotations` | Prometheus scrape annotations on the pod. |
| `metrics.serviceMonitor.*` | A ServiceMonitor, for the Prometheus Operator. |

### A real provider

Add the provider and a route to `config.gatewayYaml`, and its key to `secrets.values`:

```yaml
config:
  gatewayYaml: |
    providers:
      - type: openai
    workspaces:
      - id: default
    routes:
      - id: default
        model: "gpt-*"
        provider: openai
    api_keys:
      - key_hash: ${DVARA_API_KEY_HASH}
        workspace: default
secrets:
  values:
    DVARA_API_KEY_HASH: sha256:...
    OPENAI_API_KEY: sk-...
```

### Metrics

`/actuator/prometheus` needs a bearer token. Set it in `secrets.values.DVARA_ACTUATOR_METRICS_API_KEY`. The
ServiceMonitor sends it from the same Secret. A Prometheus that scrapes by pod annotation must be set to send it too.

## Security

The pod runs as user 999, not root, with a read-only root file system, no added capabilities and the
`RuntimeDefault` seccomp profile. `/tmp` is an `emptyDir`. The service account token is not mounted.
