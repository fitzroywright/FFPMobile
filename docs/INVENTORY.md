# Warehouse Inventory Listing

Use [Kratos](KRATOS-WAREHOUSE.md) for integration. Local API commands below are for explicit isolation only. Use a dedicated test environment for transactions.

## Service boundary

The .NET 11 host in services/FFPMobile.Api extends the signed device API. FFPMobile.FfpManagerBridge supplies IInventoryReader and ManagerInventoryReader. SQL Server is internal only. The mobile contract uses WarehouseOption, InventoryPage and InventoryRow. Replacement providers must preserve the authorization boundary, grouping and paging contract.

Common.Security authenticates through the existing AD provider, bound employee accounts and opaque expiring sessions. Existing device approval, replay checks and installation signatures apply to every request. Common.Diagnostics supplies the AD readiness probe. Common.Secrets resolves the evaluator bearer and the server-side inventory connection via the existing production OpenBao policy. No calendar service is needed for date comparisons.

### Required access before live use

* Configure the existing approved FfpManager permission service HTTPS origin, service-token secret and verified directory, subject and XAF user bindings as in WAREHOUSE-PHASE-1.md. Provision the approved staff account and enroll and approve the installation. The development identity check and mock credentials cannot read inventory.
* POST /v1/warehouse/permissions must return the verified userId, modules containing inventory-reports, and **fullInventoryWarehouseIds**, a JSON array of positive numeric warehouse IDs. This is a required extension to the ERP-side evaluator contract. A missing list, missing grant or different identity denies access. This repository has no commissioned XAF evaluator.
* The evaluator must evaluate effective navigation, report, object and member read access in the actual XAF principal's context. Include an ID only when the principal can read all rows and all projected members for that warehouse. Omit an entire warehouse if any row or member restrictions apply. Never derive grants from warehouse managers, role names or AD group guesses. Partial-scope retrieval requires a secured provider that evaluates the row criteria. The bridge does not evaluate XAF criteria in SQL.
* Use a dedicated identity with SELECT only on Inventory, Warehouses, InventoryCategories, InventorySubCategories, UnitsOfMeasure, ConditionTypes and InventoryPurposes. Require a trusted SQL certificate matching the host. The reader requests read-only intent and refuses sysadmin, db_owner and direct write or alter rights on these objects. Provisioning and auditing least privilege remain DBA responsibilities.
* Production resolves FfpManager:InventoryConnectionSecret (default ffpmobile-inventory-readonly) through ISecretProvider. Development accepts ConnectionStrings:FfpManager in an ACL-protected FFPMOBILE_CONFIG_FILE outside version control. Use Windows integrated security or an approved secret provider. No other business application is required.
* Use the existing managed offline signing key and device offlinePublicKey for offline sign-in. Never distribute the private key. Inventory does not add a credential store.

## Development

For local development only, setting `Development:TrustInventorySqlCertificate` to `true` in the private mobile configuration keeps SQL traffic encrypted but skips server identity verification. Use only on a trusted development network. The default is false. Production and deployments using Ingress:TrustLoopbackProxy always validate the SQL certificate. Android HTTPS validation and database privilege checks are unchanged.

Use the repository's sibling Common and Common.Security projects, Android SDK, JDK and .NET 11 SDK. With a trusted localhost ASP.NET development certificate, set FFPMOBILE_CONFIG_FILE to the absolute path to your private mobile configuration. Ensure local Security:SqlitePath and Devices:SqlitePath point at the intended mobile security stores. Do not reset them.

```powershell
./scripts/Start-InventoryBridge.ps1 -DeviceSerial emulator-5556
```

The script runs https://localhost:7245 in the foreground. Without configuration it uses isolated mobile security stores under artifacts/inventory and must remain closed to business access. With a serial it exports the public development certificate for the debug APK and maps emulator localhost:7241 to the host's 7245. This replaces any previous development mapping on device port 7241. Re-run the appropriate previous launcher to restore that mapping. Do not run a second app against this local port concurrently.

Open android in Android Studio, select **app-warehouse**, debug and the target emulator, then Run. Only the debug localhost origin uses the bundled development trust anchor. If continuing from a local directory-preview build, set the Run configuration launch flags to `--ez inventoryBridge true` to select the signed installation login. The standalone development branch opens the signed login by default. Under Device Settings use https://localhost:7241/ or an approved internal HTTPS origin with a trusted certificate. Register the tablet and obtain administrator approval. Sign in with the provisioned AD user. Tap Inventory and choose a warehouse.

For an internal host or Kratos, use a root HTTPS origin listed in AllowedHosts. Forward /api/warehouses and its descendants, the signed /api/auth and enrollment endpoints without rewriting paths or dropping proof headers. Keep administrator routes private. Disable shared caching and query-string logging. Trust forwarded HTTPS only from the existing loopback proxy where configured. Keep OpenAPI development-only and SQL off public networks. No proxy, DNS or firewall changes are included.

## Contract

Development OpenAPI is at /openapi/inventory.json. GET /health reports liveness. GET /health/ready requires the directory, approved evaluator and usable inventory database. POST /api/auth/login and GET /api/auth/me retain the existing proof protocol.

| GET | Result |
|---|---|
| /api/warehouses | Permitted report warehouses with id, code and name |
| /api/warehouses/{warehouse}/inventory | Page of balances or individual records |
| /api/warehouses/{warehouse}/inventory/{item} | Current summary group |
| /api/warehouses/{warehouse}/inventory/{item}/containers | Paged original records with container and serial identity |

Date Received accepts receivedFrom and receivedThrough (YYYY-MM-DD) on the inventory and containers endpoints. Both dates are inclusive. Use the same date for one day or omit either bound for an open range. Undated stock is excluded only when a receipt bound is set.

List parameters include page (1-based), size (1–100, default 30), item, search, unit, condition, category and subCategory (exact names up to 80 characters), containerNo (exact container number, up to 80 characters, also supported by the containers endpoint), from and through (inclusive expiry dates, YYYY-MM-DD), sort (name, expiry, quantity) and records (boolean). Search uses literal substring matching against code, name and description. In records mode it also matches purpose, lot, serial and container number. Unit and condition are exact. A summary search returns the entire matching balance. Adding a record-specific column selects individual records to avoid attributing one lot or serial to a group. The grid defaults to Name, Unit Of Measure, On Hand, Pending and Available. The default Name sort orders by Warehouse, SubCategory and SortCode ascending. Each request selects one warehouse. Row ID breaks ties for stable paging. Pending displays OnOrder. Quantities use comma grouping and a decimal point. Category and SubCategory are optional summary and detail columns. Tap Columns to choose optional fields and Filters for unit, condition and expiry. Swipe the grid sideways for additional fields. Pull down or tap Refresh to retrieve current data.

Pages contain warehouseId, retrievedAt (UTC bridge retrieval time, not an ERP modification timestamp), page, size, total and rows. A past-end page can have an unknown total. A summary ID is the smallest current contributing inventory row ID and is valid for the current grouping only. Refresh after a missing or changed group. Individual lines retain their own ID and carry batchId for group navigation. Decimal quantities are mapped to BigDecimal. A null quantity means unavailable. No balance is derived by subtraction. Invalid filters, invalid sessions, denied scopes, disappearing items and dependency failures return 400, 401, 403, 404 and 503 respectively. X-Correlation-ID links inventory requests to server diagnostics.

### Source reconciliation

FFP Manager Common/FFP.Module/BusinessObjects/Data/Inventory/Warehouse.cs calls DataOperations/Old/InventoryData.cs GetInventoryBalances. For a selected warehouse it groups nonzero stock by warehouse, category, subcategory, sort code, item name and UOM and sums stored OnHand, OnOrder and Available. Mobile retains unit identity, condition and expiry before totaling. Inventory.cs provides the code, description, purpose, lot, date, serial and container mappings. Inventory_ListView uses inventory lines. DailyInventory is historical opening and closing data, not the live listing. The older WCF stock-status service casts sums to integers and is unsuitable for decimal reconciliation.

The cache is a dedicated Room/SQLCipher database under core-database with the existing Android Keystore-backed database secret. A single encrypted snapshot retains up to 20 recently fetched pages for one origin and account, keyed by warehouse, item, filters, mode, sort and page. Switching scope cannot return another account's data. Online authorization prunes warehouses before reading a page. A denial clears the snapshot. Offline access requires an unexpired authorized session. Revocations cannot be learned until reconnection. Cached data is labeled with retrieval time and age. Unvisited pages are unavailable offline. Refresh does not submit transactions.

## Validation

```powershell
dotnet test tests/FFPMobile.Api.Tests
Set-Location android
./gradlew.bat :app-warehouse:assembleDebug :core-auth:testDebugUnitTest :core-ui:connectedDebugAndroidTest :core-database:connectedDebugAndroidTest
```

Before sign-off use a provisioned tablet and a dedicated permitted test account. Compare the same warehouse and cutoff in the desktop Warehouse inventory view and the grid. Sum only matching category, subcategory, sort code, name and UOM grains when comparing to desktop. Check multiple units, conditions, dated and undated records, lot and serial rows. Record quantities and retrieval times in restricted evidence. Verify another warehouse is denied with a signed request. Then test paging, search, loss of connectivity, cached access, account switching and reconnect. Test fixtures and SQL-only comparisons cannot establish live sign-off.

### Optional Location column

Inventory.Location supplies the storage position on each line. Summaries show one shared location, Multiple for distinct known values, or an em dash when any location is missing. Location does not change balance grouping. Item code and Container No remain optional after Available.
