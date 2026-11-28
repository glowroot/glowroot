# Escape special characters in central `docker-entrypoint.sh`

## What

Replaces `sed -i` regex substitutions in `central/docker-entrypoint.sh` with a
pure-Bash `update_property` helper that safely handles `/`, `|`, `&`, `\`, and
`java.util.Properties` escape sequences when writing `glowroot-central.properties`,
covered by unit tests in `DockerEntrypointTest`.

## Why

`docker-entrypoint.sh` previously substituted most environment variables with
`sed -i "s/^key=.*$/key=$VALUE/"`. This broke or silently corrupted values in
common container/Kubernetes deployments:

- Split read/write consistency levels in `CASSANDRA_CONSISTENCY_LEVEL` (documented
  as `READ/WRITE`, e.g. `ONE/ANY` or `LOCAL_ONE/LOCAL_QUORUM`) contain `/`, causing
  `sed` (`set -e`) to fail immediately on container startup.
- Secret passwords in `CASSANDRA_PASSWORD` or `JGROUPS_SYM_ENCRYPT_*_PASSWORD`
  containing `/` or `|` failed `sed`, `&` expanded to the matched `key=` text,
  and `\` (such as `\u...` or trailing `\`) either threw `IllegalArgumentException`
  or was stripped by `java.util.Properties.load`.

## How

- `central/docker-entrypoint.sh`: `update_property` escapes `\`, `\r`, `\n`, `\t`,
  `\f`, and leading space for `java.util.Properties.load`, then rewrites the
  matching `key=` line in `glowroot-central.properties` directly in Bash without
  invoking `sed`.
- `CentralModule.getCentralConfiguration`: marked `@VisibleForTesting` package-private
  so `DockerEntrypointTest` validates round-trip parsing into `CentralConfiguration`.

## Choices

Pure Bash in-place write (`> glowroot-central.properties`) avoids `sed` delimiter
and `patsub_replacement` differences across Bash versions, and also works when
`glowroot-central.properties` is bind-mounted as a single file (where `sed -i`
rename fails with `EBUSY`). Central Docker entrypoint only; embedded agent is
unaffected.

## Verification

- `mvn test -pl central -Dtest=DockerEntrypointTest` exercises `ONE/ANY`
  consistency levels, passwords with `/`, `&`, `|`, `\`, `\u...`, leading/trailing
  spaces, `*_FILE` secret mounts, multiline values, container-restart idempotency,
  and no-op startup with empty env.
