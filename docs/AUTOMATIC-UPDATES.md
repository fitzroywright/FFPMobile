# Android updates on Kratos

Warehouse, Field Officer and Security Post use core-updates. The release feed is
https://mobile-api.ffpja.org/updates/org.ffp.mobile.<app>/stable/latest.signed
where app is warehouse, fieldofficers or security. The service is static and independent of the Bridge.
Debug builds use a separate channel. Use -PupdateOrigin=https://your-host/updates for isolated tests.

## Key custody and first installation

Keep %LOCALAPPDATA%\FFPMobile\Signing restricted to the signing Windows account and SYSTEM.
The .p12 private keys have independent random passwords protected by user DPAPI.
Never regenerate a published identity or copy private keys to Kratos, Git, chat or CI artifacts.
Initialize-AndroidReleaseKeys.ps1 is for initial provisioning only. Public certificate SHA-256
fingerprints in deploy/updates/publish.py identify the approved signing identities for this installation.

Before rollout connect encrypted removable storage and run the following from the signing account
using an existing empty offline directory. Store a unique random password separately in the organization vault.

    ./scripts/Backup-AndroidReleaseKeys.ps1 -OfflineDirectory E:\FFP-Key-Backup

Confirm each backup can be opened offline with keytool -list -v -keystore FILE
and matches its pinned certificate and PrivateKeyEntry. Secure the media separately.
After a lost profile, restore the backed-up private keys using keytool -importkeystore into new
PKCS12 stores under alias release with fresh random passwords protected as in the initializer.
Re-export the public certificates with keytool -exportcert and verify all pins before signing.
DPAPI files alone cannot recover keys on another computer.

Install the verified release APK initially through managed provisioning or a trusted internal download.
Verify the package, pinned signer and hash first. Existing debug installs have different signers.
Keep them intact until drafts and pending operations are reconciled and a migration is approved.
Android will reject an incompatible signer. Never clear application data to fix an update.

## First server activation

Review the staged nginx files and approved source networks with the Kratos administrator.
For a dedicated host without a Bridge site, run from ~/ffpmobile-update-config on Kratos,
replacing arguments with actual approved private IPv4 networks.

    sudo bash enable-private-updates LAN_CIDR VPN_CIDR

Check the actual client source IP at nginx, including NAT and proxies. Avoid allowing a shared
proxy address that also carries untrusted traffic. The script checks the existing certificate,
validates nginx and probes all feeds after reload. It rolls back on failed probes.
When a Bridge host exists, merge updates.nginx into its TLS block with the approved access
restrictions scoped to the update location. Avoid duplicate virtual hosts.
Verify the feeds on the tablet network and denial from unauthorized networks.

## Independent release procedure

Increment only the selected app code and name in android/releases.properties.
From PowerShell with Android Studio, SDK, verified SSH host keys and publishing access, run

    ./scripts/New-AndroidRelease.ps1 -App warehouse -Notes 'Describe this update'
    ./scripts/Publish-AndroidRelease.ps1 -App warehouse -Code 3 -UserName USER -StageOnly

Keep the printed private staging directory for approval. The check compares the signed package,
version and file digest against the pinned certificate and existing feed. To repeat it, enter the
staged directory on Kratos and run the command for that application.

    python3 -I publish.py . --check org.ffp.mobile.warehouse 3

After approval, running python3 -I publish.py . from that same directory activates that one app.
Omitting -StageOnly from the PowerShell command also publishes immediately.

Substitute the actual code. Artifacts are under artifacts/releases/<package>/<code>.
Each latest.signed contains Base64 UTF-8 JSON and a Base64 RSA SHA-256 signature separated by a dot.
Schema 1 binds package, versionCode, versionName, minSdk, minimumSupported, bytes, sha256 and notes.
The APK filename is <versionCode>-<sha256>.apk. The publisher checks the pinned signer,
signature and hash before switching feeds under /srv/ffpmobile-updates. Release history stays
outside the download route. Roll forward with a higher version for corrections.

Optional updates are the default. For an approved compatibility change set -MinimumSupported
to the lowest safe code, after verifying device eligibility and availability of the upgrade.
Coordinate the Warehouse API setting Updates__WarehouseMinimumCode (default 1) for server
enforcement on warehouse POSTs. Deploy compatible API changes first. Version headers indicate
compatibility only. Keep authentication, device approval and permission checks enabled.

## Device verification

Use two successive release codes signed by the same key. Check startup, foreground after six
hours, manual update check, notes, deferral, interrupted download, progress, low storage,
Android install permission, cancellation, retry and installed version on reopening.
Test managed installation on an enrolled device. Confirm pending sync work and drafts survive
updates and mandatory-version blocks. Verify older, tampered, wrong-package and wrong-signer
artifacts are rejected in isolation. Keep production feeds free of test packages.
