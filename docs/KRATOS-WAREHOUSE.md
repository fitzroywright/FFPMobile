# FFP Mobile on Kratos

The standard integration origin for Warehouse Operations, Field Officer and Security Post is `https://mobile-api.ffpja.org/`. Both Android build variants use the same default. A saved explicit HTTPS override wins. Clear the override in Device Settings to return to Kratos. Do not uninstall the apps to switch environments. Do not distribute a release until the service and dependency checks below pass.

## Release order

1. Extend the existing FFPMobile.Api and FFPMobile.FfpManagerBridge contracts compatibly. Keep SQL, directory access and secrets on the server.
2. Build and verify the Bridge. Deploy the compatible version to Kratos first.
3. Complete Android changes and check on approved installations against Kratos. Use read-only validation on FFPJM. Test writes belong on a separately approved test origin and database with separate credentials and device approvals.
4. Publish Android updates through the existing updater only after authorization. Never copy transaction queues or cached accounts between origins. The outbox scopes work by origin and employee and snapshots include the configured data classification. Do not repoint an existing origin at a different database.

Local developer services are opt-in. Select the isolated HTTPS origin explicitly on the test device. Debug builds reserve the local helper trust anchor for that exact origin. Release builds use system trust. Keep automated tests isolated from live AD and SQL.

## Infrastructure

Kratos runs Debian 13 x86-64 with nginx, systemd and ASP.NET Core 11. Reserve 127.0.0.1:5197 for this service. Keep the separate Request Portal FFP Manager bridge and its SQL identity untouched. The mobile service is aegis-ffpmobile-services, with an unprivileged system identity of the same name. Releases are under /opt/aegis-ffpmobile-services/releases and current is an atomic symlink. Device and Common.Security stores survive releases under /var/lib/aegis-ffpmobile-services. Use protected backups for both. Existing sessions expire on restart.

Verify that the internal mobile-api.ffpja.org alias resolves to Kratos (10.10.0.207). Public DNS also resolves, so keep the private allowlist in place. Use the existing trusted wildcard certificate files in /etc/ssl/ffpja.org. Confirm the certificate owner's automated renewal job actually replaces adminCertificates.fullchain and adminCertificates.key and performs a validated nginx reload. A running Certbot timer alone is insufficient evidence. Verify the served leaf and expiry with openssl after renewal. The probe fails within 14 days of expiry.

The new SNI host uses the existing wildcard listeners. The generated ACL accepts loopback and only the explicitly approved LAN and VPN networks. Administration and version metadata are loopback-only. Validate both IP families and trusted source addresses after any upstream proxy or NAT. Do not create a public record or permit direct Internet ingress. Confirm the external firewall blocks unauthorized ingress. No AD, database or backend ports should be forwarded.

## Commissioning

Use a clean checkout with .NET 11 and the compatible Common.Security and Common repositories. From Windows PowerShell run

```powershell
$operator = 'fwright@fftpj.local'
.\scripts\Deploy-FFPMobile-Kratos.ps1 -UserName $operator -StageOnly -ProjectsRoot D:\Projects
```

The script tests the API, publishes Linux x64, archives it and verifies SHA-256 over host-key-verified SSH. The release ID names a private directory under ~/ffpmobile-staging. The following one-time operations require an authorized Kratos administrator. Review scripts before installation. Use the generated release ID in place of RELEASE.

```bash
cd ~/ffpmobile-staging/RELEASE/kratos
sudo bash ffpmobile-bootstrap prepare
sudoedit /etc/aegis/ffpmobile/appsettings.private.json
```

Preparation creates only the mobile identity, directories, service and deployment tools. Existing protected settings are retained. Restrict permitted deployment operators to the reviewed root-owned aegis-deploy-ffpmobile helper. The existing general Aegis deployment script does not manage this service. Do not reuse another app's credentials or deploy to its directories.

### Required protected inputs

- Supply administrator IDs and verified Common.Security account bindings. Provision the existing offline signing key corresponding to the Android verification key via Offline:PrivateKeyPath if offline access is commissioned. Never generate a replacement key during deployment.
- Configure all three XAF evaluator HTTPS origins and Bindings dictionaries in the protected settings. Each account maps to DirectoryId, SubjectId and UserId. The evaluators must serve /v1/warehouse, /v1/field-officers and /v1/security-post permission and readiness routes. Confirm actual grants with the permission-service operator. Verify both LDAPS controllers using trusted certificates. Do not enable mock login or the development SQL user.
- Provision a dedicated production OpenBao AppRole using the restricted KV v2 policy ffpmobile-openbao.hcl. Use approved secure input to create the evaluator bearer and inventory connection secrets. Supply RoleId and the protected SecretId file, owned by root and readable by the mobile service group only (0640). Arrange credential rotation and test reauthentication after restart. Do not use a short-lived SecretId without rotation. Never put keys in the bundle, GoCD variables printed in logs, or Git.
- The production target is JMDB01.fftpj.local TCP 1433, database FFPJM. The initial test deployment uses FFP on the same server. Both targets require SQL encryption and trust the presented SQL certificate without verifying its issuer or identity. This leaves a risk of server impersonation. Use separate read-only and count-processing identities. Keep StockCount:EnableProcessing false until the DBA verifies the reviewed history and correction schema, role and procedures exist in FFPJM and approves writes. The two SQL migrations in this repository are FFP test only. Never run them against FFPJM. Grant the separate count policy only after commissioning. Readiness with writes enabled verifies the processor's restricted access and required objects. An inventory-only deployment does not certify Stock Count processing.

```bash
sudo /usr/local/sbin/ffpmobile-validate
sudo -u aegis-ffpmobile-services /usr/local/sbin/ffpmobile-validate
```

Only after approval for the nginx change and specific CIDRs, run `sudo bash ffpmobile-bootstrap enable-approved-proxy "$LAN_CIDR" "$VPN_CIDR"`. This validates nginx before reload. A first activation requires the proxy, private credentials and dependencies to be ready. Use the Windows commands below.

```powershell
.\scripts\Deploy-FFPMobile-Kratos.ps1 -UserName $operator -ActivateRelease $release
.\scripts\Deploy-FFPMobile-Kratos.ps1 -UserName $operator
.\scripts\Deploy-FFPMobile-Kratos.ps1 -UserName $operator -RollbackRelease $previousRelease
```

These are alternatives for staged activation, subsequent deployment, and rollback. The helper prints the previous release. Failure restores that release and rechecks it, or stops an unsuccessful first installation. Never restore an old database over newer pending work. The optional GoCD job should invoke the same script under the approved deployment identity and use the organization's existing result notifications. No webhook is embedded.

## Operational verification

Verify the service is enabled and active, then run /usr/local/sbin/ffpmobile-probe. Inspect journalctl -u aegis-ffpmobile-services and journalctl -u ffpmobile-monitor.service. The monitor runs every five minutes. Route unit failures and sustained 401, 429 or 503 responses through approved monitoring. Use the restricted /health/version response for release ID, application version and process uptime. Verify a controlled restart before cutover. Coordinate any later production restart with the service owner.

From LAN and VPN, verify private DNS and normal certificate validation, then GET /health and /health/ready. Check that unauthenticated inventory requests fail. Using approved physical or emulator installations verify enrollment, AD login, effective permissions for each app, session renewal and expiry, an allowed and a denied warehouse, inventory search and details, and the unposted count list and /api/warehouses/stock-counts/status. Never submit a live count as a deployment check. Record access denials and check that public and admin endpoints remain restricted.

### Transition from an existing private update host

For the first Bridge activation on a host already running ffpmobile-updates, stage the
release with -StageOnly. The staging script places deploy/updates/updates.nginx beside activate-with-updates
in the staged kratos directory. Review the staged files and compare against the approved
build before running administrative commands. Run sudo python3 -I check-bridge-settings.py
for presence checks and sudo /usr/local/sbin/ffpmobile-validate for protected settings.
Provision the authorized evaluator, bindings, device administrators and secrets before activation.
Use sudo bash activate-with-updates from the staged kratos directory instead of running
enable-approved-proxy. This preserves the existing client list and download locations,
checks all manifests, and runs the standard release helper with readiness checks.
The original nginx site is backed up and restored on activation failure.
For later releases use the normal deployment procedure.

### FFP test commissioning

Keep the test origin isolated from production. Use an independent production origin and device store
for FFPJM. Preserve test caches and outstanding submissions. The server requires an explicit
Kratos:Database of FFP or FFPJM, checks both connection targets and rejects mismatched count classifications.
The FFP wire classification is for cache and submission isolation. AD and XAF remain mandatory.

1. Stage using Deploy-FFPMobile-Kratos.ps1 -StageOnly. For first boot only, run tools/InitialDeviceAdmin
   with a fresh private folder, AD login, verified domain objectGUID and user objectGUID.
   Transfer only accounts.db via SSH to the restricted staging folder. Verify its SHA256 independently.
   Run sudo python3 -I prepare-ffp-test.py LOGIN SHA256 once. Never replace a populated account store.
2. For the initial FWright check run bash check-ffp-identity without sudo. This checks FFP using a
   temporary interactive Kerberos session. It does not assign roles.
3. The OpenBao administrator must create an independent ffpmobile-test policy from
   ffpmobile-test-openbao.hcl and a dedicated AppRole with that policy and default.
   Populate secret/aegis/ffpmobile-test/{ffpmobile-inventory-readonly,ffpmobile-xaf-service-token}
   using KV v2, field value. Use a least-privilege SQL login, trusted TLS and a dedicated XAF bearer.
   Plan rotation for a restart-capable SecretID. The installer performs a validation login and
   revokes that token. Run sudo python3 -I install-test-approle.py using the protected prompts.
4. In protected settings configure approved HTTPS permission origins and verified bindings per app.
   The service needs /v1/{warehouse,field-officers,security-post}/ready and /permissions.
   Never substitute the Request Portal Bridge. Bind the Common.Security account ID to
   DirectoryId, SubjectId and XAF UserId. A device administrator has no implicit staff access.
5. After configuration review run sudo bash commission-ffp from the staged kratos directory.
   This checks the read-only test profile and installs the updated validator before transitioning
   the existing private update site. Confirm health/ready, approve each device using authenticated
   administration, then test AD sign-in, authorized inventory and count reads. Count writes require
   separate processor commissioning. Do not post counts or run production migrations.
### SQL provisioning for FFP testing

Run from the new staged kratos directory as the authorized AD operator, without sudo.
Use a short-lived OpenBao token restricted to creating the KV v2 entry
secret/data/aegis/ffpmobile-test/ffpmobile-inventory-readonly. Keep credentials out of command arguments.

    python3 -I provision-ffp-reader.py --create-reader

The procedure checks permissions via Kerberos before prompting for the token. It stores a fresh
reader secret with CAS 0 before creating the login and user in a SQL transaction. It refuses
existing users or secrets. If provisioning fails after saving the secret, reconcile both systems
before another attempt. An unused secret can remain if the SQL transaction fails.
Use the same encrypted SQL policy for the reader and processor. HTTPS validation remains enabled.
For paired tests run the following from the staged kratos directory after deploying this release with the existing reader. Skip creation if the dedicated processor was already successfully provisioned.

    python3 -I provision-ffp-reader.py --team-processor --create-processor
    sudo python3 -I enable-team-processor.py

The first command needs create access to secret/data/aegis/ffpmobile-test/ffpmobile-count-processor.
The second needs read/update on sys/policies/acl/ffpmobile-test. It extends the known policy to read only this additional secret, validates AppRole access, backs up settings and the validator, and restarts only Mobile. Failed readiness restores reader settings. The policy grant and SQL identity persist. To roll back before deploying an older version restore both protected files from the printed backup with cp -a, restart aegis-ffpmobile-services and run ffpmobile-probe. Review removal of the additional policy grant separately.
Only active bound XAF administrators assigned as team leaders can submit team counts through this profile. Legacy submissions, returns and inventory writes remain disabled.

### Approved administrator-only FFP test profile

After initial AD binding and AppRole setup, run bash enable-ffp-admin-test from the
new staged kratos directory as fwright, without sudo. This supersedes the separate
evaluator setup for this test only. It requires an interactive sudo session and
a fresh FWright Kerberos login. SQL uses the configured encrypted connection.
The script grants column-level SELECT on the four XAF identity and role objects
to FFPMobile_FFP_Reader, checks the role as that reader, enables the protected
Kratos:FfpTestXafAdministrators setting, and commissions the release with update routes.
The reader grants and settings persist if service activation fails. A retry can
reuse an unpacked release. Check the service logs before retrying.

Keep the initial verified administrator binding for each app to identify the trusted AD domain.
Staff use their AD login directly on an approved installation. No per-employee import is needed.
The FFP reader needs the three additional SELECT columns in deploy/kratos/grant-employee-lookup.sql.
That grant script is scoped to the FFP test reader. Provision equivalent read access for other targets.
The Bridge requires a unique active Employee.LoginName and active XAF username match, then
checks application permissions. This test profile still requires an active XAF administrator role.
The external permission evaluator remains responsible for restricted roles in other environments.
Common.Security enrolls staff only. Device administration stays explicit. The mobile account database
stores the AD and Manager identifiers in mobile_employee_links per database. Preserve this table
when backing up accounts. Conflicts, disabled or suspended accounts and changed identifiers require
review. Repeated sign-in never replaces an existing mapping. Count processing defaults to disabled. Before any full-service rollout disable
the test setting and configure the approved external evaluator for all three apps.
Never reuse the test reader for FFPJM.

### Directory identifier format

For both the default naming context and the user, read the binary LDAP objectGUID
property and construct a .NET Guid from the byte array. For example, use
`[guid]::new([byte[]]$entry.Properties["objectGUID"][0]).ToString("D")` on a DirectorySearcher
result. Never insert hyphens into an ADSI native hexadecimal identifier. Its first three
fields are byte reversed relative to the canonical GUID string.

For a confirmed initial FFP test domain byte-order error only, run
`sudo python3 -I repair-directory-guid.py LOGIN VERIFIED_DOMAIN_GUID VERIFIED_SUBJECT_GUID`
from the staged kratos folder. It backs up the mobile settings and accounts under /root,
checks the subject and active admin binding, updates the scope and three application
mappings, invalidates prior sessions on change and restarts only FFP Mobile.
It never grants device approval. Run the separate approval helper afterward.
