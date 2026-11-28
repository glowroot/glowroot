# glowroot-central Helm chart

Deploys [Glowroot Central](https://github.com/glowroot/glowroot) using the official
`glowroot/glowroot-central` image.

Cassandra is **not** bundled. Provide contact points (and a 32-character hex
`symmetricEncryptionKey`) via values or an existing Secret.

Agent install / Service DNS: [Kubernetes wiki](https://github.com/glowroot/glowroot/wiki/Kubernetes).

Community predecessor (admin-heavy, patched image):
[novumrgi/helm glowroot chart](https://github.com/novumrgi/helm/tree/master/charts/glowroot).

## Install

```bash
helm install glowroot ./helm/glowroot-central \
  --set cassandra.contactPoints=cassandra.default.svc \
  --set cassandra.symmetricEncryptionKey=0123456789abcdef0123456789abcdef
```

## Agent

```properties
collector.address=http://glowroot-glowroot-central-collector:8181
agent.id=MyApp::pod-a
```

Use the release’s `*-collector` Service name and port **8181**, not UI **4000**.

## admin-default.json

Set `adminDefault.enabled=true` and `adminDefault.json` to a JSON object string
(or an inline YAML map in your values file). Applied only on **first** Central
bootstrap (empty `central_config`).

On Glowroot Central **0.14.9+** (#729), `ldap` / `smtp` / `httpProxy` may use
plain `"password"`, which Central converts to `encryptedPassword` (requires
`cassandra.symmetricEncryptionKey`). On **0.14.8**, pre-encrypt into
`"encryptedPassword"` with `java -jar glowroot-central.jar encrypt-password`.

## Values

| Key | Description | Default |
| --- | --- | --- |
| `image.repository` | Central image | `glowroot/glowroot-central` |
| `image.tag` | Image tag (defaults to chart `appVersion`) | `""` |
| `cassandra.contactPoints` | Cassandra hosts | `""` |
| `cassandra.consistencyLevel` | Cassandra read/write consistency | `""` |
| `cassandra.symmetricEncryptionKey` | 32-char hex | `""` |
| `cassandra.existingSecret` | Secret with Cassandra keys | `""` |
| `glowrootOpts` | JVM options (`GLOWROOT_OPTS`) | `""` |
| `extraEnv` | Extra container env vars | `[]` |
| `serviceAccount.create` | Create a dedicated ServiceAccount | `false` |
| `service.ui.port` | UI Service port | `4000` |
| `service.collector.port` | gRPC Service port | `8181` |
| `adminDefault.enabled` | Mount admin-default.json | `false` |
| `ingress.enabled` | Create Ingress for UI | `false` |
