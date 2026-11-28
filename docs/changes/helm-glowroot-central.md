# Official glowroot-central Helm chart + admin-default password encrypt

## What

Adds `helm/glowroot-central` for Central only, and fixes `AllAdminConfigUtil`
so plain LDAP/SMTP/HTTP-proxy passwords in `admin-default.json` are encrypted
on apply (`remove(password)`) with null/empty handling and unit tests.

## Why

Operators ask for an upstream Helm chart (#1240 / Discussion #973). Separately,
#729 left `"password"` in the JSON tree when seeding from `admin-default.json`
or posting `/backend/admin/json`, failing `ImmutableAllCentralAdminConfig`
deserialization.

## How

- Chart: stock `glowroot/glowroot-central` image (`image.tag` defaults to
  `Chart.yaml` `appVersion`, bumped on stable releases by `release.yml`);
  UI `:4000` + gRPC `:8181` (`appProtocol: grpc`); `/liveness` (`startupProbe` +
  `livenessProbe`) and `/readiness` HTTP probes (`ui.contextPath`-aware);
  `glowrootOpts` (`GLOWROOT_OPTS`) + `extraEnv`; external Cassandra via
  values/Secret; optional `ServiceAccount`, `admin-default.json` mount (JSON
  string or inline YAML map), and `Ingress`; OpenShift-compatible security
  context defaults
- CI (`build.yml`): runs `helm lint` and positive/negative `helm template`
  assertions
- `AllAdminConfigUtil`: `remove("password")`, null/empty password support, and
  `AllAdminConfigUtilTest`

## Choices

No Bitnami subchart / no forked image. Single replica only for now (`helm`
fails if `replicaCount > 1` until JGroups clustering is wired). Does **not**
add `helmMode` re-apply every restart (#733 stays open for that). Embedded
users can ignore.

## Verification

- `helm lint` and `helm template` pass for standard, `existingSecret`,
  `serviceAccount.create=true`, `ui.contextPath`, `ingress.enabled=true`, and
  `adminDefault` (JSON string & YAML map) modes, and fail without contact
  points / valid 32-char hex encryption key (unless `existingSecret`), when
  `replicaCount > 1`, or when `adminDefault.enabled=true` with empty/invalid JSON
- `mvn test -pl common2` passes `AllAdminConfigUtilTest`
- Real cluster: UI :4000, agents at `*-collector:8181`
