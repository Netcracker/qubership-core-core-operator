# Composite Structure Synchronization

## Overview

Automatic synchronization of **Composite Structure** topology from Consul KV store to Kubernetes ConfigMaps. After successful reconciliation of a Composite CR, the mechanism watches Consul for structure changes and maintains a `topology` ConfigMap with the current topology (baseline and satellite namespaces with blue-green deployment roles).

---

## How It Works

### Background: Distributed Composite Structure

A **composite structure** consists of multiple Kubernetes namespaces working together as a logical application unit. Each namespace:
- Has its own **core-operator** instance running
- Contains its own **Composite custom resource** (CR)
- Represents a piece of the overall composite topology

When a Composite CR is reconciled, **each operator writes its namespace's portion** of the composite structure to Consul KV.

This creates a **distributed configuration** where the complete composite structure is assembled from contributions of multiple operators across different namespaces.

### What This Mechanism Adds

This synchronization mechanism solves a key challenge: **making the complete composite structure easily accessible within Kubernetes**.

When any part of the composite structure changes in Consul, **every core-operator in every namespace**:

1. **Watches Consul for changes** - Continuously monitors the complete composite structure in Consul
2. **Aggregates the full topology** - Collects all namespace contributions into a unified view
3. **Publishes to local ConfigMap** - Writes the complete structure to a `topology` ConfigMap in its namespace

**Result**: Every namespace gets a **local, up-to-date ConfigMap** containing the full composite structure, enabling applications and controllers to discover the topology without direct Consul access.

**Key Principle**: Consul remains the source of truth (written by all operators), while ConfigMaps provide convenient Kubernetes-native access to the aggregated structure (read by applications).

---

## Configuration Parameters

### Application Properties

Set in `application.properties` or via system properties:

| Property                                        | Description | Default |
|-------------------------------------------------|-------------|---------|
| `cloud.composite.structure.sync.enabled`        | Enable/disable synchronization feature | `true` |
| `cloud.composite.structure.sync.check-interval` | ConfigMap ownership check interval (ms) | `300000` (5 min) |
| `cloud.consul-long-poll.retry-time`             | Delay before retry on Consul error (ms) | `20000` (20 sec) |
| `cloud.consul-long-poll.on-success-delay-time`  | Delay between successful polls (ms) | `3000` (3 sec) |

### Deployment Parameters

Set as environment variables in deployment manifest:

| Variable | Description | Default |
|----------|-------------|---------|
| `CLOUD_PROVIDER` | Cloud provider identifier (included in output JSON) | `OnPrem` |

### Requirements

- Consul API endpoint accessible from operator pod
- Operator pod has permissions to create/update ConfigMaps in its namespace

---

## Input and Output

### Consul KV Structure (Input)

After Composite CRs reconciliation, the composite structure is automatically written to Consul KV at:

```
composite/{compositeId}/structure/{namespace}/{attribute}
```

**Attributes**:
- `compositeRole`: `baseline` or `satellite`
- `bluegreenRole`: `controller`, `origin`, or `peer`
- `controllerNamespace`: Reference to controller namespace (for origin/peer namespaces)

### Example

**In Consul KV**:
```
# Baseline with blue-green roles
composite/baseline-origin/structure/baseline-controller/compositeRole = baseline
composite/baseline-origin/structure/baseline-controller/bluegreenRole = controller

composite/baseline-origin/structure/baseline-origin/compositeRole = baseline
composite/baseline-origin/structure/baseline-origin/bluegreenRole = origin
composite/baseline-origin/structure/baseline-origin/controllerNamespace = baseline-controller

composite/baseline-origin/structure/baseline-peer/compositeRole = baseline
composite/baseline-origin/structure/baseline-peer/bluegreenRole = peer
composite/baseline-origin/structure/baseline-peer/controllerNamespace = baseline-controller

# Satellite with blue-green roles
composite/baseline-origin/structure/satellite-controller/compositeRole = satellite
composite/baseline-origin/structure/satellite-controller/bluegreenRole = controller

composite/baseline-origin/structure/satellite-origin/compositeRole = satellite
composite/baseline-origin/structure/satellite-origin/bluegreenRole = origin
composite/baseline-origin/structure/satellite-origin/controllerNamespace = satellite-controller

composite/baseline-origin/structure/satellite-peer/compositeRole = satellite
composite/baseline-origin/structure/satellite-peer/bluegreenRole = peer
composite/baseline-origin/structure/satellite-peer/controllerNamespace = satellite-controller
```

**In `topology` ConfigMap**:
```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: topology
  namespace: operator-namespace
  labels:
    app.kubernetes.io/managed-by: core-operator
    app.kubernetes.io/part-of: Cloud-Core
  ownerReferences:
    - apiVersion: core.netcracker.com/v1
      kind: Composite
      name: composite
      uid: ed5df067-667e-4b35-ac5f-5eeda9b2046c
      controller: true
      blockOwnerDeletion: false
data:
  data: >-
    {
      "cloudProvider": "OnPrem",
      "composite": {
        "baseline": {
          "controller": "bs-controller",
          "origin": "bs-origin",
          "peer": "bs-peer"
        },
        "satellites": [
          {
            "controller": "sat-controller",
            "origin": "sat-origin",
            "peer": "sat-peer"
          }
        ]
      }
    }
```

where:
- `cloudProvider`: Cloud provider identifier from `CLOUD_PROVIDER` deployment variable
- `composite.baseline`: Single baseline namespace with optional blue-green roles (controller/origin/peer as strings)
- `composite.satellites`: Array of satellite namespaces, each with optional blue-green roles

---

## ConfigMap Ownership Management

### Purpose

The ownership check mechanism allows **dynamic handover of ConfigMap management** between different operators. This is essential for:
- **Controlled migration**: Ownership can be transferred to another operator by changing ConfigMap's `ownerReferences`
- **Automatic stop**: core-operator stops managing ConfigMap when ownership is lost

### How It Works

1. Every `checkInterval` (default 5 min), watcher calls `configMapClient.shouldBeManagedByCoreOperator()`
2. **ConfigMapClient** checks ConfigMap's `app.kubernetes.io/managed-by` label:
   - If label points to another operator returns `false`
   - Other vice return `true` (core-operator manages config map by default)
3. **If owner**: Starts/continues Consul polling
4. **If not owner**: Stops Consul polling immediately via `session.cancel()`
5. ConfigMap can be claimed by another operator by changing the `managed-by` label

---

## Detailed Design

### How It Works

1. **Composite CR reconciliation** completes → saves CR to `CompositeCRHolder` → starts `CompositeStructureWatcher`
2. `CompositeStructureWatcher` schedules periodic ownership checks (every 5 min by default)
3. **Ownership check**: `ConfigMapClient.shouldBeManagedByCoreOperator()` checks label → continue or stop
4. If owner, starts **ConsulLongPoller** to watch `composite/{id}/structure` path
5. **Consul long-polling**: Blocks until data changes or timeout
6. On change, fires CDI event **CompositeStructureUpdateEvent**
7. **CompositeStructureChangeListener** observes event:
   - Calls **CompositeStructureTransformer** to parse Composite Structure
   - Serializes to JSON
   - Gets Composite CR from **CompositeCRHolder** (for owner reference)
   - Calls **K8sResourceWriter** to persist (async with retry)
8. **K8sResourceWriter** calls **ConfigMapClient** to create/update ConfigMap with owner reference

### Key Features

- **Long-Polling**: Efficient change detection using Consul blocking queries (no constant polling overhead)
- **Ownership Management**: Prevents conflicts in multi-operator environments; allows controlled handover
- **Fault Tolerance**: Exponential backoff retry (3s → 30s max, up to 10 attempts) on K8s API failures
- **Event-Driven**: CDI events decouple components

### Component Flow

```mermaid
sequenceDiagram
    participant Reconciler as BaseCompositeReconciler
    participant Holder as CompositeCRHolder
    participant Watcher as CompositeStructureWatcher
    participant Poller as ConsulLongPoller
    participant Consul as Consul KV
    participant CDI as CDI Event Bus
    participant Listener as CompositeStructureChangeListener
    participant Transformer as CompositeStructureTransformer
    participant Writer as K8sResourceWriter
    participant ConfigClient as ConfigMapClient
    participant K8s as Kubernetes API

    Note over Reconciler: CR Reconciliation Completes
    Reconciler->>Holder: set(compositeResource)
    Reconciler->>Watcher: start(compositeId)
    activate Watcher

    Note over Watcher: Every 5 minutes
    loop Periodic Ownership Check
        Watcher->>ConfigClient: shouldBeManagedByCoreOperator()
        ConfigClient->>K8s: Get ConfigMap
        K8s-->>ConfigClient: ConfigMap (with labels)
        ConfigClient-->>Watcher: Check managed-by label

        alt Is Owner
            Watcher->>Poller: startWatch(key, eventFactory)
            activate Poller

            Poller->>Consul: GET /v1/kv/composite/{id}/structure?index=X&wait=570s
            Note over Consul,Poller: Blocking query - waits for changes
            Consul-->>Poller: 200 OK (data changed)

            Poller->>CDI: fire(CompositeStructureUpdateEvent)
            deactivate Poller

            CDI->>Listener: @Observes CompositeStructureUpdateEvent
            activate Listener

            Listener->>Transformer: transform(consulEntries, cloudProvider)
            activate Transformer
            Transformer-->>Listener: CompositeStructure
            deactivate Transformer

            Listener->>Listener: Serialize to JSON

            Listener->>Holder: get()
            Holder-->>Listener: Composite CR (for owner reference)

            Listener->>Writer: requestUpdate(configMapName, data, owner)
            activate Writer

            Writer->>ConfigClient: createOrUpdate(name, namespace, data, owner)
            activate ConfigClient

            ConfigClient->>K8s: Get existing ConfigMap
            K8s-->>ConfigClient: ConfigMap or null

            ConfigClient->>ConfigClient: Check ownership & merge labels

            ConfigClient->>K8s: Server-Side Apply ConfigMap<br/>(with ownerReferences)
            K8s-->>ConfigClient: ConfigMap updated
            deactivate ConfigClient

            Writer-->>Listener: CompletionStage<Void>
            deactivate Writer
            deactivate Listener

            Note over K8s: topology ConfigMap<br/>updated with full topology
        else Not Owner
            Note over Watcher: Another operator manages ConfigMap
            Watcher->>Watcher: Stop polling (if running)
        end
    end
    deactivate Watcher
```

---

## Components

**Package**: `com.netcracker.core.declarative.service.composite`

### Main Classes

- **BaseCompositeReconciler**: Triggers watcher on CR reconciliation completion; saves CR to holder
- **CompositeCRHolder**: Thread-safe holder for current Composite CR; provides access to owner reference
- **CompositeStructureWatcher**: Orchestrator; manages ownership checks and polling lifecycle
- **ConfigMapClient**: Kubernetes ConfigMap manager; checks ownership via `managed-by` label; uses server-side apply
- **ConsulLongPoller**: Consul integration with long-polling pattern (blocking queries)
- **CompositeStructureChangeListener**: CDI event observer; orchestrates transformation and persistence
- **CompositeStructureTransformer**: Parses Consul KV entries to `CompositeStructureConfigMapPayload`
- **K8sResourceWriter**: Kubernetes persistence with async writes and retry logic (10 retries, exponential backoff)

### Key Supporting Components

- **ConfigMapClient**: Manages ConfigMap lifecycle with ownership awareness via `app.kubernetes.io/managed-by` label
- **CompositeCRHolder**: Thread-safe holder for Composite CR; provides access to CR for setting owner references on ConfigMap

### Model

- **CompositeStructure**: Domain model records (`NamespaceRoles` with controller/origin/peer)
- **CompositeStructureUpdateEvent**: CDI event containing Consul KV entries
- **LongPollSession**: Handle for cancellable polling session

---

## Class Diagram

```mermaid
classDiagram
    class BaseCompositeReconciler {
        +onReconciliationCompleted()
    }
    class CompositeCRHolder {
        +set(composite)
        +get() Composite
    }
    class CompositeStructureWatcher {
        +start(compositeId)
        -ensureWatchState()
    }
    class ConfigMapClient {
        +shouldBeManagedByCoreOperator() boolean
        +createOrUpdate(name, namespace, data, owner)
    }
    class ConsulLongPoller {
        +startWatch() LongPollSession
    }
    class CompositeStructureChangeListener {
        +onCompositeStructureUpdate(event)
    }
    class CompositeStructureTransformer {
        +transform(entries)
    }
    class K8sResourceWriter {
        +requestUpdate(name, payload, owner)
    }

    BaseCompositeReconciler --> CompositeCRHolder : saves CR
    BaseCompositeReconciler --> CompositeStructureWatcher : starts
    CompositeStructureWatcher --> ConfigMapClient : checks ownership
    CompositeStructureWatcher --> ConsulLongPoller : uses
    ConsulLongPoller --> CompositeStructureChangeListener : fires event
    CompositeStructureChangeListener --> CompositeCRHolder : gets CR
    CompositeStructureChangeListener --> CompositeStructureTransformer : uses
    CompositeStructureChangeListener --> K8sResourceWriter : uses
    K8sResourceWriter --> ConfigMapClient : creates/updates
```

---
## Baseline ReferenceGrant (Istio)

### Purpose
With `SERVICE_MESH_TYPE=Istio`, fallback HTTPRoutes of satellite namespaces point at Services of the baseline
(`public-gateway-service`, `private-gateway-service`, `internal-fallback-gateway-istio`). A cross-namespace backendRef
needs a Gateway API `ReferenceGrant` in the baseline namespace. core-operator keeps the grant
`composite-fallback-routes` in sync with the composite structure received from Consul. It uses the same event flow as
the `topology` ConfigMap:

`CompositeStructureChangeListener` → `ReferenceGrantPublisher` → `K8sResourceWriter` → `ReferenceGrantClient`

### Content
- `spec.from`: `HTTPRoute` in the **origin and peer** namespace of every satellite. Controller namespaces are skipped.
- `spec.to`: Services `public-gateway-service`, `private-gateway-service`, `internal-fallback-gateway-istio`.
- Labels: `app.kubernetes.io/name`, `part-of`, `managed-by`, `managed-by-operator`, `processed-by-operator`.
  There is no sessionId label, the same as for `topology`.
- With no satellites there is nothing to grant. `spec.from` must not be empty, so the grant is deleted instead.

### Where the grant exists
The grant exists in **exactly one** baseline namespace:

| Baseline layout | Grant lives in | Other baseline namespaces |
|---|---|---|
| No blue-green | the baseline (origin) namespace | - |
| Blue-green | the baseline **controller** namespace | origin and peer namespaces have no grant |

The holding namespace is taken from the baseline roles in the Consul structure (`baseline.controller()`, otherwise
`baseline.origin()`). If the structure has no baseline, the Composite CR of the namespace is used instead
(`controllerNamespace`, otherwise `originNamespace`).

A namespace that is **not** the holder removes its own grant, if it owns it (`ReferenceGrantClient.remove`). So when a
controller appears for an existing baseline, the origin's `CompositeStructureChangeListener` receives the structure
update and the origin deletes its grant, while the controller creates its own.

### Long-polling Consul: all baseline namespaces keep doing it
Only one namespace holds the grant, but **every baseline namespace** (controller, origin and peer) keeps long-polling
`composite/{compositeId}/structure`. The origin and peer must keep watching: they only learn that a controller appeared,
or that roles changed, from the structure update, and then they have to remove their grant.

`CompositeStructureWatcher` re-evaluates this on its periodic check (`cloud.composite.structure.sync.check-interval`,
5 minutes by default):

```
poll = ownsTopologyConfigMap  ||  (referenceGrantPublisher.isActive() && ownsReferenceGrant)
```

- `isActive()`: `SERVICE_MESH_TYPE=Istio` and the Composite CR of this namespace is a baseline. Satellites never poll
  for the grant.
- `ownsReferenceGrant`: the grant is absent, or its `app.kubernetes.io/managed-by` label is `core-operator`.
  A baseline namespace without a grant (an origin or peer, or a holder that has not written it yet) therefore counts as
  owning it and keeps polling.
- The long-poll stops only when **both** conditions are false: another owner took the grant and core-operator no
  longer owns `topology`. The next periodic check starts it again if ownership comes back.
- If core-operator owns `topology`, the long-poll runs regardless of the mesh type and the grant, as before.

### Ownership
Ownership uses the same mechanism as for `topology` (`OwnedResourceClient`), with one difference:

| Existing object | `topology` ConfigMap | ReferenceGrant |
|---|---|---|
| does not exist | owned | owned |
| `managed-by: core-operator` | owned | owned |
| no `managed-by` label | owned (taken over) | **not owned**: created by someone else (for example Helm), never taken over, updated or deleted |
| other `managed-by` value | not owned | not owned |

Ownership is checked in two places:
1. Periodically by the watcher, to decide whether to long-poll (see above).
2. Before each write or delete, which re-reads the grant. The write sends the read `resourceVersion` for optimistic
   locking. If something else changes the grant in between, Kubernetes answers 409, the retry re-reads it and
   re-checks ownership.

### Write behaviour
- Writes run asynchronously in `K8sResourceWriter` with exponential backoff, up to 10 attempts or 5 minutes.
- A 4xx response other than 408/409/429 aborts retrying (`NonRetryableK8sException`). 409, 5xx and I/O errors are retried.
- The grant has no status, so nothing is tracked after a successful apply.
- The publishers for `topology` and for the grant are independent: a failure of one does not block the other.
- The grant has no owner reference, so it survives a re-create of the Composite CR.
- Publishing happens from the Consul update only. `BaseCompositeReconciler` doesn't publish it, because the structure
  derived from a baseline CR has no satellites.

### Deployment
- `SERVICE_MESH_TYPE` (`Core` or `Istio`, default `Core`) is passed to the operator through the deployment env.
- `helm-templates/core-operator/templates/referencegrant-rbac.yaml` renders a Role and RoleBinding for an Istio baseline
  only (`BASELINE_ORIGIN` is empty). It has no `*`: `get`, `update`, `patch` and `delete` are limited by
  `resourceNames: composite-fallback-routes`, and `create` can't be limited by name. The RBAC is rendered in every
  baseline namespace, because origin and peer need `delete`.
- The grant must not be rendered by the mesh-config chart, since an unlabeled grant is never taken over.
