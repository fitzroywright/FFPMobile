:ON ERROR EXIT
SET XACT_ABORT ON;
SET QUOTED_IDENTIFIER ON;
IF DB_NAME()<>'FFP' OR @@TRANCOUNT<>0 THROW 51000,'Requires a clean FFP test session',1;
BEGIN TRANSACTION;
SET NOCOUNT ON;
DECLARE @sheet bigint,@wh bigint,@assignment int,@a uniqueidentifier,@b uniqueidentifier,
 @leadA bigint,@leadB bigint,@pair int,@teamA int,@teamB int,@event int,
 @item bigint,@ref bigint,@unit bigint,@condition bigint,@now datetimeoffset=SYSDATETIMEOFFSET();
SELECT TOP 1 @leadA=e.ID,@a=u.Oid FROM dbo.Employees e JOIN dbo.PermissionPolicyUser u ON u.UserName=e.LoginName JOIN dbo.PermissionUsers p ON p.Oid=u.Oid WHERE u.IsActive=1 AND e.IsActive=1 AND u.GCRecord IS NULL ORDER BY e.ID;
SELECT TOP 1 @leadB=e.ID,@b=u.Oid FROM dbo.Employees e JOIN dbo.PermissionPolicyUser u ON u.UserName=e.LoginName JOIN dbo.PermissionUsers p ON p.Oid=u.Oid WHERE u.IsActive=1 AND e.IsActive=1 AND u.GCRecord IS NULL AND e.ID<>@leadA AND u.Oid<>@a ORDER BY e.ID;
SELECT TOP 1 @ref=i.ID,@wh=i.WarehouseID,@unit=u.ID,@condition=c.ID FROM dbo.Inventory i
 JOIN dbo.Warehouses w ON w.ID=i.WarehouseID JOIN dbo.UnitsOfMeasure u ON u.ID=i.UnitOfMeasureID
 JOIN dbo.ConditionTypes c ON c.ID=i.ConditionTypeID
 WHERE i.IsActive=1 AND i.GCRecord IS NULL AND i.Name IS NOT NULL AND i.Code IS NOT NULL AND i.Description IS NOT NULL
 AND u.Name IS NOT NULL AND c.Name IS NOT NULL AND i.WarehouseID=2 ORDER BY i.ID;
IF @ref IS NULL OR @b IS NULL THROW 51001,'No suitable reference',1;
INSERT dbo.StockCountEvents(Name,StartDate,EndDate) VALUES('Integration rollback',GETDATE(),GETDATE());
SET @event=SCOPE_IDENTITY();
INSERT dbo.CountSheets(StockCountEventID,WarehouseID,Name,DateCounted,IsPosted,IsInventoryLocked,IsDeleted,CountSheetNo)
 VALUES(@event,@wh,'Rollback verification',GETDATE(),0,0,0,-9999);
SET @sheet=SCOPE_IDENTITY();
INSERT dbo.CountSheetItems(CountSheetID,Name,Description,UnitOfMeasureID,ConditionTypeID,Code)
 VALUES(@sheet,'Controlled check','Temporary',@unit,@condition,'00077');
SET @item=SCOPE_IDENTITY();
INSERT dbo.CountTeams(Name,Leader,LeaderAccount) VALUES('A',@leadA,@a);
SET @teamA=SCOPE_IDENTITY();
INSERT dbo.CountTeams(Name,Leader,LeaderAccount) VALUES('B',@leadB,@b);
SET @teamB=SCOPE_IDENTITY();
INSERT dbo.CountTeamPairs(Name,TeamA,TeamB) VALUES('Pair',@teamA,@teamB);
SET @pair=SCOPE_IDENTITY();
INSERT dbo.CountTeamAssignments(Sheet,Pair,Location,Bin) VALUES(@sheet,@pair,'Test','01');
SET @assignment=SCOPE_IDENTITY();
INSERT dbo.AssignmentCounts(Assignment,Item) VALUES(@assignment,@item);
DECLARE @workA bigint=4503599627370496+2*@assignment;
DECLARE @workB bigint=@workA+1,
 @id uniqueidentifier=NEWID(),@client uniqueidentifier=NEWID(),@xml xml,@added bigint;
SET @xml=CONCAT('<lines><item id="',@item,'" qty="42.125"/><add client="',@client,'" ref="',@ref,'" unit="',@unit,'" condition="',@condition,'" qty="8.25"/></lines>');
EXECUTE AS USER='MobileCountTest';
IF ISNULL(HAS_PERMS_BY_NAME('dbo.Inventory','OBJECT','UPDATE'),1)<>0 THROW 51001,'Unsafe account',1;
EXEC dbo.AcceptTeamCount @id,@b,@workB,@wh,'test-b','device-b','rev',@now,0x01,@xml;
SELECT @added=ItemID FROM dbo.TeamCountAddedItems WHERE ClientID=@client AND SubmissionID=@id;
IF @added IS NULL OR (SELECT COUNT(*) FROM dbo.MobileTeamLines WHERE WorkID=@workA AND OwnQuantity IS NULL AND CanEnter=1)<>2 THROW 51001,'Blind count or mapping failed',1;
IF NOT EXISTS (SELECT 1 FROM dbo.MobileTeamLines WHERE WorkID=@workB AND ItemID=@added AND OwnQuantity=8.25) THROW 51001,'Missing quantity',1;
SET @xml=CONCAT('<lines><item id="',@item,'" qty="0"/><item id="',@added,'" qty="8.25"/></lines>');
SET @id=NEWID();
EXEC dbo.AcceptTeamCount @id,@a,@workA,@wh,'test-a','device-a','rev',@now,0x02,@xml;
REVERT;
INSERT dbo.TeamCountReviews(Result,Action,Reason,Supervisor,ReviewedUtc,Round,Sequence)
 SELECT Oid,0,'Recount test',@a,GETUTCDATE(),1,1 FROM dbo.AssignmentCounts WHERE Assignment=@assignment AND Item=@item;
IF (SELECT COUNT(*) FROM dbo.MobileTeamLines WHERE WorkID IN (@workA,@workB) AND CanEnter=1 AND RoundNo=2 AND OwnQuantity IS NOT NULL)<>2 THROW 51001,'Restore failed',1;
IF EXISTS(SELECT 1 FROM dbo.MobileTeamLines WHERE WorkID IN (@workA,@workB) AND ItemID=@added AND CanEnter=1) THROW 51001,'Unrelated line unlocked',1;
SELECT SideA,RoundNo,OwnQuantity,CanEnter FROM dbo.MobileTeamLines WHERE WorkID IN (@workA,@workB) ORDER BY ItemID,SideA;
PRINT 'FFP controlled team test passed';
ROLLBACK;