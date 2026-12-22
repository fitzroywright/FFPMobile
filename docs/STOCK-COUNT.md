# Warehouse stock count drafts

## Scope

The current increment reads unposted sheets and saves physical counts on this device. No server write, queue, stage selection, posting or inventory adjustment is available. Save Progress closes a saved local draft. A local draft is not an accepted count.

## Configuration

Use the existing API startup and enrollment flow in INVENTORY.md. Set FfpManager:DemoData in the protected FFPMOBILE_CONFIG_FILE, or override with FfpManager__DemoData=true for a test host. Restart the API after switching environments. Set false for operational data (default). This flag describes the data, independently of authentication, database names, SQL privileges, host, certificate and build mode. It does not redirect the database connection, grant access or substitute mock records. Always configure the matching connection and permission evaluator. Keep distinct environments on distinct HTTPS origins. Offline devices retain the last downloaded classification until they reconnect.

The API returns demoData on warehouse options, inventory pages and count headers. The client labels demo results and partitions saved quantities by mode, server, account, warehouse and sheet. Inventory refresh discards cached pages from the other mode. Never mix live and test data in one API instance.

The permission service must explicitly return stock-counts and fullCountDraftWarehouseIds for the verified XAF user. Include only warehouses where effective sheet, line, reference, field and local count-entry rights cover the entire warehouse. Omit any warehouse with narrower restrictions. Inventory report access alone never grants count access. No submission permissions are inferred.

### XAF administrative access

The preferred source is the configured HTTPS FFP Manager effective permission service. Its decisions, including denials, take precedence. For installations without that service, FfpManager:UseXafAdministrativeRoles can explicitly enable direct verification of the XAF administrative role. Set FfpManager:Bindings for the Common account ID to its verified DirectoryId, SubjectId and XAF UserId (PermissionPolicyUser.Oid). Never use a mobile-supplied username or SQL role to grant access.

The direct provider uses the inventory connection and needs SELECT access to the XAF user, membership and role tables. It verifies the active FFP PermissionUser and nondeleted administrative role on every request. It allows report warehouses for inventory and active warehouses for count drafts. It cannot interpret restricted roles, object criteria or member rules and denies access without a current administrative assignment. Configure the effective permission service for those users. DemoData only labels the data and partitions cached results. It does not control access.

The Warehouse dashboard displays XAF-granted operations. A granted operation without a registered workflow is disabled. Neither the administrative role nor a visible tile enables submission or posting.

## Read contracts

Both calls require the signed enrolled Warehouse installation and a current bearer session. Development OpenAPI includes both under /openapi/inventory.json.

* GET /api/warehouses/stock-counts returns unposted, nondeleted headers with id, warehouseId, warehouse, number, name, description, date, lines and demoData.
* GET /api/warehouses/{warehouse}/stock-counts/{sheet} returns header and items. Each item has id, productNo, name, description, unit, condition and expiry. Absent reference values remain null. Only the selected sheet is downloaded.

Run app-warehouse from Android Studio. Sign in online with AD, open Stock Count, choose an authorized warehouse and open a sheet before going offline. Search by product number, name or description. Expand a line for more information. Enter a nonnegative decimal up to the SQL money maximum with at most four decimal places. Blank means uncounted. A saved 0 means counted. Wait for Saved on device. Reopen with the same account. Refresh detects changes in visible sheet content and retains the prior draft on conflict. This comparison cannot establish count stage or replace a server revision.

## Integration evidence and unresolved requirements

FFP.Module/DataOperations/StockCount.cs initializes FirstCount, SecondCount and FinalCount from OnHand in snapshot preparation. GetKeyFromItem uses name, description, UOM ID, condition ID and expiry. PostCountSheet consumes FinalCount and can change stock. The mobile bridge never invokes posting. The legacy ManagerServices InventoryData import maps quantities by import order and matches name and UOM. It does not establish a safe mobile stage, serial or duplicate policy.

Current CountSheetItems has no container or serial column. ProductNo is sparse. Do not assume it is a barcode. Obtain the authoritative barcode relation, stage and recount policy, authorized write contract, XAF audit path, concurrency and durable submission receipt before enabling additions or submissions. No stock counts have been written to FFP during these tests.
