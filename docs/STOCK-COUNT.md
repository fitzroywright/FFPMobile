# Warehouse stock count

## Scope

The deployed capability requires an authorized reader. Counting, scanning and permitted additions save encrypted local drafts. Submission requires an approved FFP Manager processing provider. None is registered by default. No production counts can be submitted in this build.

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

## Using Warehouse

Follow INVENTORY.md to run the API and configure the HTTPS origin. Run app-warehouse in Android Studio. Sign in online with AD and open Stock Count. Search or filter the authorized headers. Download each required sheet while connected. The detail response includes a blind snapshot, revision, Code mappings and authorized reference data. The version 1 stageId field echoes the sheet revision for compatibility. Clients never select a count field.

Use Find Code for an exact string, a keyboard scanner with Enter or Scan for a single camera capture. Keep leading zeros. Choose between matching lines by description, unit, condition and expiry. The downloaded warehouse catalogue supports offline lookup. Reopen online to refresh it. A missing mapping does not prove that a product does not exist. Add Item requires an explicit grant and a catalogue entry. Choose valid reference IDs. A duplicate offers Open Existing Item or Cancel. No master records are created.

Count accepts 0 through 922337203685477.5807 with at most four decimal places. Untouched and cleared lines default to zero. Progress tracks entered quantities separately. Confirmation shows the number of defaults and the snapshot includes every line, including default zeros. Save Progress closes the local draft. Reopen under the same account and origin. Room migration 1 to 2 preserves existing downloads and quantities. A staged draft is partitioned by window and revision. Retain conflicting data for review. Never clear application storage as a recovery procedure.

## Processing contract and release gate

The signed version 1 JSON submission resource is /api/warehouses/{warehouse}/stock-counts/{sheet}/submissions. POST supplies submissionId, warehouseId, sheetId, stageId, revision, demoData, timestamp, existing line quantities and additions with client IDs. GET /{id} relative to that resource returns a processing receipt. Employee and installation come from authenticated context. Defaults for StockCount:MaxLines and StockCount:MaxBytes are 20000 and 4194304. Limits apply to submission only.

Submit for Processing uses the downloaded revision. Confirmation queues the complete snapshot in the encrypted outbox even when the processing provider is temporarily unavailable. In that case the user is warned that queueing locks the draft. The server independently checks the current revision, write permissions, complete line set and verified submission history. Online synchronization checks for a matching receipt before retrying. After restart, renew the online session for the same account. A conflict or rejection retains the draft. A pending transaction is never proof of acceptance. Missing ICountProcessing returns 503. Tests inject a fixture only.

## FFP Manager decision required before writes

FFP.Module/DataOperations/StockCount.cs initializes all three quantities from OnHand in DEBUG preparation. The legacy InventoryData import uses file order and matches only name and unit. Neither establishes an active stage. Only FFP Manager posts count sheets and adjusts balances. The Bridge must never call PostCountSheet or write to inventory tables. Limit business writes to count sheet items. Keep headers read-only and use a restricted operation with no inventory write privileges. Audit and receipt metadata must remain separate from inventory.

Prepared lines lack a dependable Code in the sampled FFP data. The reader maps Inventory.Code using the preparation grouping of warehouse, name, description, unit ID, condition ID and expiry. Preserve multiple codes for a group. ProductNo and serial numbers are not barcode substitutes. CountSheetItems does not identify a container or serial. No evidence supports assigning a unique inventory row to an ambiguous group.

Proposed test-only extension, pending business approval

1. Use verified accepted submission history per sheet across all users. The first acceptance writes FirstCount and FinalCount. Every subsequent distinct acceptance writes SecondCount and FinalCount, preserving FirstCount. Resolve retries by receipt before planning writes. Unknown legacy history blocks submission. Mobile supplies all lines with zero defaults.
2. Implement ICountProcessing using a secured Manager operation. Within one transaction lock and recheck the unposted sheet, permissions, active window, line identities, references and revision. Reject stale or conflicting snapshots. Recheck ExpectedPriorSubmissions and apply only non-null planned fields, including explicit zeros. Advance the sheet revision atomically.
3. Persist audit, submission ID, actor, device, payload fingerprint, stage, revision, timestamp and new line ID mappings atomically. Return the original receipt for an identical retry and reject changed content under a reused ID. Keep the inventory SQL reader read-only.
4. Before rollout test concurrent requests, rollback, response loss, replay, stage changes and prior quantity preservation against a designated isolated sheet. Reconcile Android receipts with Manager and verify unchanged balances. Test physical camera and keyboard scanners separately.

No Manager schema changes or stock writes were performed for this increment.
