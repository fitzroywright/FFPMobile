# Warehouse stock count

## Scope

The deployed capability requires an authorized reader. Counting, scanning and permitted additions save encrypted local drafts. Submission requires an approved FFP Manager processing provider. SQL processing is opt-in and has been exercised only against FFP test.

## Configuration

Use the existing API startup and enrollment flow in INVENTORY.md. Set FfpManager:DemoData in the protected FFPMOBILE_CONFIG_FILE, or override with FfpManager__DemoData=true for a test host. Restart the API after switching environments. Set false for operational data (default). This flag describes the data, independently of authentication, database names, SQL privileges, host, certificate and build mode. It does not redirect the database connection, grant access or substitute mock records. Always configure the matching connection and permission evaluator. Keep distinct environments on distinct HTTPS origins. Offline devices retain the last downloaded classification until they reconnect.

The API returns demoData on warehouse options, inventory pages and count headers. The client labels demo results and partitions saved quantities by mode, server, account, warehouse and sheet. Inventory refresh discards cached pages from the other mode. Never mix live and test data in one API instance.

The permission service must explicitly return stock-counts and fullCountDraftWarehouseIds for the verified XAF user. Include only warehouses where effective sheet, line, reference, field and local count-entry rights cover the entire warehouse. Omit any warehouse with narrower restrictions. Inventory report access alone never grants count access. No submission permissions are inferred.

### XAF administrative access

The preferred source is the configured HTTPS FFP Manager effective permission service. Its decisions, including denials, take precedence. For installations without that service, FfpManager:UseXafAdministrativeRoles can explicitly enable direct verification of the XAF administrative role. Set FfpManager:Bindings for the Common account ID to its verified DirectoryId, SubjectId and XAF UserId (PermissionPolicyUser.Oid). Never use a mobile-supplied username or SQL role to grant access.

The direct provider uses the inventory connection and needs SELECT access to the XAF user, membership and role tables. It verifies the active FFP PermissionUser and nondeleted administrative role on every request. It allows report warehouses for inventory and active warehouses for count drafts. It cannot interpret restricted roles, object criteria or member rules and denies access without a current administrative assignment. Configure the effective permission service for those users. DemoData only labels the data and partitions cached results. It does not control access.

The Warehouse dashboard displays XAF-granted operations. A granted operation without a registered workflow is disabled. The dashboard itself grants no permissions. Posting is never exposed.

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

Submit for Processing uses the downloaded revision. Confirmation queues the complete snapshot in the encrypted outbox even when the processing provider is temporarily unavailable. In that case the user is warned that queueing locks the draft. The server independently checks the current revision, write permissions, complete line set and verified submission history. Online synchronization checks for a matching receipt before retrying. After restart, renew the online session for the same account. A conflict or rejection retains the draft. A pending transaction is never proof of acceptance. Missing ICountProcessing returns 503. The API tests use a fixture. The SQL smoke test runs separately.

## Submission history

Only FFP Manager posts sheets and adjusts inventory. The API never calls PostCountSheet. The processor writes count sheet items and acceptance history in one SQL transaction. It never updates headers. Each accepted submission, including a recount with identical quantities, gets its own submission number per sheet. Select a sheet again online after acceptance to download the new revision and start a zero-default draft. Existing edits are isolated by revision. Do not erase a pending draft.

CountSheetSubmissions stores one immutable receipt per accepted snapshot with a unique ID, sheet, warehouse, sequence, employee, installation, revision, client timestamp, server UTC timestamp, data classification and payload hash. CountSheetSubmissionItems stores every submitted line, its quantity and identity at acceptance, including the mapping from new client IDs. Later edits to names or quantities do not alter earlier history. Use deploy/sql/count-history-report.sql with a bigint @SheetID in an authorized reporting session. Never expose previous counts to a blind-count client.

The Bridge checks signed installation, session, warehouse and XAF grants. It serializes processing per sheet, repeats validation under a serializable transaction and locks the unposted sheet. A retry with the original ID, actor, device and payload returns the original receipt, including added IDs. A changed body, stale revision or mismatched device conflicts. Failed operations roll back. No row represents a pending request. Pending data lives in the encrypted Android outbox.

## FFP test configuration

1. Apply deploy/sql/001-count-history-FFP.sql once with sqlcmd -b against the FFP test database. This script is intentionally restricted to FFP. Do not rerun on an initialized database. Test with deploy/sql/test-count-history.sql using sqlcmd -b. Its temporary sheet is rolled back on completion. Identity numbers can advance.
2. Configure StockCount:EnableProcessing=true. Use a separate SQL principal that belongs to MobileCountProcessor. It has reference and history reads and EXECUTE on dbo.AcceptMobileCount. It cannot directly modify dbo tables. Never grant db_owner or inventory writes. Supply the connection via Common.Secrets using StockCount:ConnectionSecret (default ffpmobile-count-processor). Retain the existing read-only inventory connection.
3. For isolated loopback Development with no trusted proxy, Development:UseFfpCountTestUser=true can use the configured FFP connection to impersonate MobileCountTest, a dedicated database user without a login. The Windows development identity requires impersonation rights. This test path uses a non-pooled connection and development certificate trust. Never use that option on a deployed host.
4. The effective XAF evaluator must grant stock-counts, fullCountDraftWarehouseIds and countSubmissionWarehouseIds. Adding lines also requires countAdditionWarehouseIds. Existing direct administrative role verification maps all three to active warehouses. Missing write grants deny processing. Keep production disabled pending migration review.
5. Use only a designated test sheet. Confirm that the first mobile acceptance may initialize FirstCount on that sheet. Do not switch an existing operational sheet to mobile mid-cycle. This increment does not infer legacy submissions from quantities, backfill lost counts or reconstruct earlier manual edits.

## Review and corrections

Use the checked-in API and Warehouse build together. Apply 001 once, then deploy/sql/002-count-review-FFP.sql with sqlcmd -b to FFP test before enabling review. 002 adds an append-only return record per submission, MobileCountStatus, ReturnMobileCount and a lock check on AcceptMobileCount. It verifies the expected 001 procedure definition. An unexpected definition aborts the migration for inspection. Neither script runs at API startup. An isolated developer host must forward the CountReturnWarehousesAsync decision to its XAF evaluator just as it forwards submission rights.

The existing signed Warehouse routes are extended as follows.

* GET /api/warehouses/stock-counts/status returns authorized sheet IDs, warehouse IDs, numbers, latest mobile submission identifiers and sequence, workflow status, return reason and timestamp, and the effective canReturn flag. No previous quantities are exposed. The editable list excludes posted, deleted and inventory-locked sheets. The read-only status list includes locked sheets and posted sheets with mobile history.
* POST /api/warehouses/{warehouse}/stock-counts/{sheet}/submissions/{id}/return accepts a JSON object with one reason string of 1–400 characters. It requires a current signed device session, stock-counts, draft access and countReturnWarehouseIds from XAF. The direct administrative provider applies its existing active-administrator check. The transaction verifies that the specified submission is still the latest for the unlocked, unposted sheet in the current environment. Identical retries by that employee and installation are safe. A different return for the same submission conflicts. Returns preserve previous quantities, headers and receipts.
* POST /api/warehouses/{warehouse}/stock-counts/{sheet}/submissions continues to accept version 1 complete snapshots. A return changes the opaque revision, invalidating offline work against the earlier revision. No client-selected stage is accepted. The next successful submission supersedes the open return and retains its audit trail.

To request a correction, an authorized reviewer opens the submitted sheet online with no unsubmitted edits, selects Return for correction and supplies a reason. Refresh or reopen the sheet to see the new state. The same employee and installation may recover their own returned snapshot on first download. Other employees count blind. A corrected submission is a new recount. Distinct accepted attempts remain available by receipt ID. The only posting action is FFP Manager's secured StockCountController action invoking StockCount.PostCountSheet. Refresh in Warehouse to see its result. Do not post an inventory adjustment during mobile verification.

Room keeps the existing encrypted schema. It stores revision pointers, state metadata, random attempt IDs and receipts as scoped downloads. Existing outbox IDs remain usable. On upgrade an unchanged sheet can import its earlier quantities and added lines transactionally. Stale work remains in the previous partition. Review retained counts and explicitly re-enter verified quantities against the current sheet. Rejected attempts can be revised without overwriting their outbox rows. Offline queues retry with the same ID and matching account when a valid online session is available. After session expiry sign in online again.

### Formal verification still required

Use a designated FFP test sheet only. Exercise authorized and denied returns, race a return against submission, lose the network after acceptance, repeat an identical request and attempt an altered replay. Check moved, posted and locked sheets with prepared fixtures. Check both old and new draft partitions after upgrade and restart, account switching, receipt mapping for added lines, offline edits and recovery. Verify camera, keyboard scanners and rapid scans on physical equipment. Confirm tablet and phone layouts with large fonts and keyboard open. Verify history reconciliation, XAF permission scope and inventory immutability. No test should invoke posting on live data.

## Retiring FirstCount and SecondCount

1. Keep both columns during transition. For mobile submissions the history tables are authoritative. Submission 1 populates FirstCount and FinalCount. Later submissions replace SecondCount and FinalCount. The existing XAF posting operation consumes FinalCount. It remains unchanged.
2. Before cutover inventory all SQL objects, reports, integrations, XAF model references and archived data. Review FFP.Module BusinessObjects/Data/Inventory/CountSheetItem.cs, DataOperations/StockCount.cs (debug initialization and consolidation), InventoryCount.Designer.cs and InventoryCountValuation.Designer.cs. Review ManagerServices StockStatusModel.cs and InventoryData.cs for import and compatibility requirements. Move non-mobile count entry and imports to the same history semantics before relying exclusively on history.
3. Convert consumers to submission 1 and the latest submission numbered at least 2, by sheet and item. Preserve null for missing observations. Never manufacture history for older counts. Archive legacy-only values with provenance, and reconcile totals, additions and recounts in a restored test copy.
4. Once verified, change the compatibility projection in dbo.AcceptMobileCount to update FinalCount and the concurrency version only. Remove the two legacy fields from CountFields, update mapping tests and retire XAF bindings. Monitor a complete count cycle and verify posting in an isolated environment.
5. Drop the old columns only in a separately approved, backed-up migration after every consumer has switched. Retain the ability to restore the projection from history and the archived legacy snapshot. This change drops no fields.
