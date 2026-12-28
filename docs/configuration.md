# Configuration — 1.0.0

For a first installation, follow [Certificates and application.properties](certificates-and-configuration.md) before using this reference. It explains how to prepare both certificate files and configure their passwords.

`application.properties` is the installation's plain-text settings file. Copy [the example configuration](../examples/service-config.properties) to `config/application.properties` relative to the service working directory, replace its placeholders, and restart after edits. The example filename `service-config.properties` is not loaded automatically. Do not put the external configuration inside `quarkus-app`. Environment variables and Java system properties can override file values.

## Mandatory external settings

Add these to config/application.properties BEFORE replacing the distribution. Example lab values are shown only here; they are no longer bundled defaults:

```properties
dps.target-name=DEMO
dps.ldap-host=demodc01.demo.tornbergs.consulting
dps.ldap-port=636
dps.search-base=OU=Tornbergs,DC=demo,DC=tornbergs,DC=consulting
# Replace with the actual restricted service account DN, not Administrator.
dps.allowed-bind-dn=YOUR_SERVICE_ACCOUNT_DN
```

The target name must match the JSON payload's target. Keep your existing HTTPS/LDAPS certificate configuration and passwords. No directory endpoint, target, search base or allowed bind identity is assumed. Missing required settings prevent startup, even if startup-validation is disabled. Quarkus environment/system-property overrides remain supported; there is no hard-coded fallback. The supported deployment location is config/application.properties relative to the service working directory.

No certificates or secrets are included in the archive. See [release and upgrade instructions](release-1.0.0.md) for replacement and rollback.

## Incoming JSON diagnostics

```properties
dps.log-request-payload=true
quarkus.log.category."consulting.tornbergs.directory".level=DEBUG
# TRACE also includes these DEBUG messages.
dps.log-request-payload-max-chars=16384
```

Restart. A POST writes `request=iga-... payload={...}` before field mapping/validation, including unexpected fields, then the usual outcome/error. This logs a compact representation of valid JSON, not original whitespace. Authentication headers are never captured. Known credential/secret fields are redacted recursively, including password, token, authorization, credentials, API/private keys, headers and allData. Malformed JSON is logged as INVALID_JSON_OMITTED plus character count; scalar/array bodies are omitted. This prevents accidentally recording credentials from content that cannot be parsed/redacted. Valid JSON with wrong fields/types remains visible, making IG script errors diagnosable. JSON escaping prevents multiline log injection. Oversized diagnostics are marked TRUNCATED; normal body-size enforcement remains 64K.

Redaction is based on field names, not a guarantee against secrets placed in arbitrary fields. Send AD credentials only in the Authorization header, not the JSON body. DN/GUID data in logs still requires restricted access. Set dps.log-request-payload=false after troubleshooting. Payload logging requires BOTH the flag and DEBUG/TRACE; merely setting TRACE does not enable body logging.

## Default review

| Setting | Bundled default / policy |
|---|---|
| dps.allowed-bind-dn | None; mandatory external value |
| dps.target-name | None; mandatory external value |
| dps.ldap-host | None; mandatory external value |
| dps.ldap-port | None; mandatory external value |
| dps.search-base | None; mandatory external value |
| HTTPS certificate and LDAP truststore paths/passwords | No bundled credentials/certificates; external values required for production startup |
| quarkus.http.host | 127.0.0.1, local-only binding; override explicitly for remote clients |
| quarkus.http.port | 8080; unused when production HTTP is disabled |
| HTTPS listener port | Set explicitly externally (your lab uses 8444); framework defaults apply if omitted |
| dps.connect-timeout-ms / operation-timeout-ms | 5000 each, review for your network and IG timeout |
| dps.max-concurrent-requests | 16 (explicit external overrides remain effective) |
| dps.max-waiting-requests | 16 |
| dps.capacity-wait-timeout-ms | 1000 |
| quarkus.http.limits.max-body-size | 64K |
| dps.probe-enabled | false |
| dps.startup-validation | true; disabled only by test profile/local override |
| dps.log-request-payload | false |
| dps.log-request-payload-max-chars | 16384 (effective range 256–65536) |
| Application logging | INFO; DEBUG/TRACE available |
| File logging | logs/directory-provisioning-service.log, rotation 10M / five backups |

No outgoing AD DNS name, IP address or Administrator DN remains in packaged configuration. Example scripts still contain target DEMO, which must be changed to match deployment config; they are examples, not server defaults.

## Account creation policy (1.2.0-SNAPSHOT)

See [Account creation](account-creation.md) for placement from IG, employeeID references, single-valued text allowlists and domain name suffixes. Defaults: dps.creation-max-suffix=100; allowed attributes sAMAccountName,userPrincipalName,givenName,sn,displayName,title,department,mail,description; required attributes sAMAccountName,userPrincipalName,givenName,sn. Invalid policy configuration prevents startup.

## Reference resolution wait (1.3.1-SNAPSHOT)

`dps.account-reference-wait-ms=10000` is the default wait for missing employeeID references on membership additions (range 0–30000). The wait does not apply to DN/GUID lookup, membership removal or deletion. Allow additional LDAP-operation time in the IG read timeout. See [business-role provisioning](business-role-provisioning.md).

## Profile updates (1.4.0-SNAPSHOT)

`dps.update-allowed-attributes=otherTelephone,department` enables these two fields by default. This is separate from creation attributes. Names are case-insensitive; invalid/reserved names or an empty list prevent startup. AD schema and ACL validation still apply. See [profile attribute updates](attribute-updates.md).

## LDAP admission (1.4.1-SNAPSHOT)

See [LDAP capacity](ldap-capacity.md) for active/waiting limits, bounded waits, Retry-After, diagnostics and upgrade validation. Restart after changing capacity settings.
