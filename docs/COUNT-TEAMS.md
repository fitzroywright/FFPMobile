# Warehouse count teams

## Deployment order

Use matching development/count-team-storage revisions in FFPManager and FFPMobile. These changes require DBA and XAF security review. Keep new events disabled until all servers, authorized tablets and the Manager desktop client have been upgraded. A legacy processor must never accept an event count. Do not switch a sheet with pending drafts, in-flight submissions or legacy receipts to event mode.

1. Review the existing Inventory columns using Common/FFP.Module/InventoryStorage.sql in FFPManager. The test database already contains both optional varchar(20) columns. Existing values are preserved.
2. Review Common/FFP.Module/CountTeamSchema.sql for Manager. The script is a one-time schema addition. Apply deploy/sql/003-team-count.sql only after it and the existing restricted MobileCountProcessor role are available. Use sqlcmd with -b to stop on failure. Never apply the FFP-only history scripts to FFPJM. Do not enable automatic XPO schema updates against live data.
3. Review XAF rights before granting access. Limit creation of TeamCountReview to supervisors and restrict changing assignments and locking them to authorized managers. Keep history and review entries read-only after creation. Review record-level warehouse restrictions on all new XAF types, including nested lists and exports. Keep the stock count processor separate from inventory credentials. No inventory write permission is needed for tablet submissions.
4. Deploy the Bridge first. A verified application identity, authorized warehouse, active matching leader and assignment are all required. Continue to use the existing XAF permission source. No evaluator, device approval or warehouse permission is bypassed. Install the matching Warehouse build after a successful controlled integration test.

## Manager workflow

Create the event and prepare a sheet in each warehouse using the existing snapshot process. Create the teams with an employee and matching active Manager account as leader. The leader is implicit in the roster. Add other employees and roles under Members. Pair the two teams, set the event on each sheet and assign each physical area in Count Teams. A blank bin covers the whole location. An entirely blank address covers the warehouse. Do not assign overlapping areas. Select the existing sheet items for each assignment under Results. The same sheet item can have a separate contribution in several areas. Do not regenerate the snapshot after assigning lines.

Review discrepancies by assignment in Assignment Counts. Use Team Count Reviews to request another round for a line, correct a submitted side with a reason, or reconcile a discrepancy with a reason. The previous entries persist. Lock reconciled assignments before posting. The existing Manager posting routine consolidates per sheet item. Team submissions themselves do not post or adjust inventory. Verify source-container allocation in a disposable Manager database before enabling posting.

## Mobile contracts

The existing stock-count listing, detail, submission and receipt routes use the public work ID returned by the API. Treat IDs as opaque. A team header includes team.sheetId (Manager sheet key), assignmentId, eventName, pairName, side, location, bin, leader and members. The side is resolved on the server. Team IDs in the work range starting at 2^52 partition the existing offline draft and outbox keys. Never construct the work ID from user input.

The previous map contains only the authenticated side's quantities. readOnlyLines protects completed lines. An assigned count requires explicit entries including zero. Changed revisions get new local partitions. Review retained drafts before discarding anything. The processor checks the authenticated identity again and verifies the snapshot under a serializable transaction. New count lines on the tablet remain a legacy-sheet feature. For event counts a manager must assign a prepared line to the relevant area.

Inventory list and container queries accept location and bin filters. Summary rows separate storage positions. Sort values location and bin use the other address component as a secondary key. Legacy sheets combining positions display a multiple-position indicator.

## Verification

Run the API test project, core-auth unit tests, Warehouse debug build and core-ui Android test package build. For a repeatable isolated SQL check create a new empty LocalDB database named FFPTeamFixture_ followed by a unique suffix. From the FFPMobile root run sqlcmd against that database with -b -v ManagerSchema="PATH_TO_MANAGER/Common/FFP.Module/CountTeamSchema.sql" -i deploy/sql/test-team-count.sql. Use a path without spaces. The fixture contains no live credentials or records.

Before release test the actual secured XAF screens, leader reassignments, correction races, paired tablets, reconnect after a lost receipt, real barcode hardware, multi-warehouse data and reports. Verify the trusted HTTPS permission service and FFPJM access separately. Never exercise live posting during deployment.