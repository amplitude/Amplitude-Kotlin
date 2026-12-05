# Remote Config

Fetches a nested configuration blob from Amplitude's remote-config service and
delivers slices of it to subscribers, keyed by a dot-path. The model mirrors the
iOS (`AmplitudeCore-Swift`) and Web clients so behavior is consistent across SDKs.

- **Entry point:** `Amplitude.remoteConfigClient` → `RemoteConfigClientImpl`
- **Endpoint:** `GET https://sr-client-cfg.amplitude.com/config?api_key=…&config_group=android`
  (EU: `sr-client-cfg.eu.amplitude.com`)
- **Storage:** the full nested blob + a fetch timestamp are cached; slices are
  resolved from the blob at delivery time via `resolveDotPath`.

## Key types

| Type | Purpose |
|------|---------|
| `RemoteConfigClient` | Public interface: `subscribe(key, deliveryMode, callback)` and `updateConfigs()`. |
| `Key` (sealed) | `AnalyticsSdk`, `Diagnostics`, `SessionReplayPrivacyConfig`, `SessionReplaySamplingConfig`, and `Custom("dot.path")` for an arbitrary section. |
| `DeliveryMode` | `All` or `WaitForRemote(timeoutMs)` — controls only the *initial* delivery. |
| `RemoteConfigCallback` | `onUpdate(config: ConfigMap?, source: Source, timestamp: Long?)`. |
| `Source` | `CACHE` or `REMOTE`. |

### Callback contract

`onUpdate(config, source, timestamp)`:

- `timestamp == null` → the fetch **failed** (config is `null`).
- `timestamp != null`, `config == null` → fetch succeeded but the **key is absent**.
- `config != null` → resolved config slice (never contains null values).

## Delivery semantics

- **`subscribe` always delivers an initial callback** — cache, remote, or a failure
  signal — so callers can reliably gate setup on it. The mode controls only this
  *initial* delivery; afterward every subscriber receives subsequent successful
  fetches as updates.
- **`All`**: delivers cache immediately (if present). When that cache is stale or
  absent, it also fetches remotely. It receives every subsequent successful fetch.
- **`WaitForRemote(timeout)`**: reuses fresh cached config immediately; otherwise
  blocks the *initial* delivery on the remote up to `timeout`. On failure/timeout
  it falls back to cache, else a failure signal. After
  that initial callback it receives subsequent fetches as updates, the same as `All`.
- **Any successful fetch** — whether triggered by a `subscribe` or by
  `updateConfigs()` — delivers the latest config to **all** current subscribers
  (de-duplicated per subscriber by `fetchId`). Failures are never fanned out, so
  subscribers keep their last valid config. Subscriptions and `updateConfigs()`
  honor a **12-hour cooldown** while the Android app is in the background and
  a **15-minute cooldown** otherwise. Foreground entry requests a refresh.
  New clients reuse valid, fresh persisted config, including after a process
  restart, and report `CACHE` with the original fetch timestamp. Reusing config
  does not extend the cooldown.
  An in-memory success also enforces the cooldown when persistence fails.
  Failed fetches do not start a new cooldown.

## Internals

A single shared in-flight fetch (`Deferred<FetchOutcome>`) backs every subscribe
and refresh, so concurrent callers share one network call. Each fetch gets a
monotonic `fetchId`; remote deliveries are de-duplicated per subscriber by it, so
a refresh broadcast can never double-deliver and a late subscriber is never
missed. The fetch coroutine only produces the outcome (it does **not** invoke
callbacks), so a slow subscriber can't delay other awaiters.

```mermaid
flowchart TD
    SUB["subscribe(key, mode, cb)"] --> CACHE["read cache<br/>(deliver CACHE if a blob is cached,<br/>config may be null if the key is absent)"]
    CACHE --> SRC
    REFRESH["updateConfigs()<br/>rate-limited refresh"] --> SRC

    SRC{"config source?"}
    SRC -->|"fetch in flight"| JOIN["join the shared fetch"]
    SRC -->|"recent success or fresh saved config"| REUSE["reuse config<br/>(no network call)"]
    SRC -->|"otherwise"| FETCH["GET /config?config_group=android<br/>then store blob + timestamp"]

    JOIN --> OUT["FetchOutcome<br/>Success(blob, ts, fetchId) · Failure"]
    REUSE --> OUT
    FETCH --> OUT
    OUT --> CB["onUpdate(config, source, timestamp)"]
```

> **Delivery routing:** a `subscribe` delivers only to its own caller; a successful
> `updateConfigs()` refresh broadcasts to all current subscribers. Remote deliveries
> are de-duplicated per subscriber by `fetchId`, so the two paths never double-deliver
> the same fetch — and a `CACHE` never lands after a `REMOTE`.

```mermaid
sequenceDiagram
    participant C as Caller
    participant RC as RemoteConfigClient
    participant S as Storage
    participant N as Network

    C->>RC: subscribe(Key, All, cb)
    RC->>S: read cached blob
    alt blob is cached
        RC-->>C: onUpdate(config-or-null, CACHE, ts)
    end
    opt cache is stale or absent
    RC->>N: GET /config?config_group=android
    alt success
        N-->>RC: nested blob
        RC->>S: write blob + timestamp
        RC-->>C: onUpdate(slice, REMOTE, ts)
    else failure (and nothing delivered yet)
        RC-->>C: onUpdate(null, REMOTE, null)
    end
    end
```

## Compatibility

`RemoteConfigClient` is an **internal mechanism** (autocapture, diagnostics,
session replay) and is gated behind `@RestrictedAmplitudeFeature` (a
`@RequiresOptIn` marker) — it is not part of the supported public surface.

The alignment with iOS/Web changed the shape of these types. The changes are
binary-incompatible, so anyone who referenced the previous (ungated) symbols
must update:

| Before | Now | Migration |
|--------|-----|-----------|
| `Key` was an `enum class` | `Key` is a `sealed class` | `Key.valueOf(...)` / `Key.values()` no longer exist; use the data objects (`Key.AnalyticsSdk`, …) or `Key.Custom("dot.path")`. |
| `onUpdate(config: ConfigMap, source, timestamp: Long)` | `onUpdate(config: ConfigMap?, source, timestamp: Long?)` | Handle `null`: `timestamp == null` means the fetch failed; `config == null` with a non-null timestamp means the key is absent. |
| individual `config_keys` fetches | single `config_group=android` blob | No caller change; the client resolves slices from the blob via the same `Key`. |
