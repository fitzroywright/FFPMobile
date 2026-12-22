# FFP Mobile

Three native Android applications share Kotlin, Jetpack Compose and a common HTTPS API configuration. Their default integration target is `https://mobile-api.ffpja.org/`. See [Kratos commissioning and rollback](docs/KRATOS-WAREHOUSE.md) for prerequisites.

| App | Android package |
| --- | --- |
| Field Officers | `org.ffp.mobile.fieldofficers` |
| Warehouse & Operations | `org.ffp.mobile.warehouse` |
| Security Post | `org.ffp.mobile.security` |

Open `android/` in Android Studio. See the [Android development guide](docs/ANDROID.md) for setup, APKs, the emulator and device settings.

Build, verify and deploy backward-compatible API changes before distributing dependent Android updates. The service under `services/FFPMobile.Api` hosts `FFPMobile.FfpManagerBridge`. Keep all database connections server-side.
