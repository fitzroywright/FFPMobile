-- Review after CountTeamSchema.sql. Requires the existing restricted processing role.
SET ANSI_NULLS ON;
SET QUOTED_IDENTIFIER ON;
SET ANSI_WARNINGS ON;
SET ARITHABORT ON;
SET ANSI_PADDING ON;
SET CONCAT_NULL_YIELDS_NULL ON;
SET NUMERIC_ROUNDABORT OFF;
SET XACT_ABORT ON;
BEGIN TRANSACTION;
CREATE TABLE dbo.TeamCountReceipts (
 SubmissionID uniqueidentifier PRIMARY KEY, WorkID bigint NOT NULL, WarehouseID bigint NOT NULL,
 AssignmentID int NOT NULL REFERENCES dbo.CountTeamAssignments(Oid),
 LeaderAccount uniqueidentifier NOT NULL REFERENCES dbo.PermissionUsers(Oid),
 AccountID nvarchar(200) NOT NULL, Device nvarchar(100) NOT NULL,
 Revision varchar(64) NOT NULL, PayloadHash binary(32) NOT NULL,
 Captured datetimeoffset NOT NULL, ReceivedUtc datetime2 NOT NULL, TeamRoster nvarchar(max) NULL
);
CREATE TABLE dbo.TeamCountAddedItems (
 SubmissionID uniqueidentifier NOT NULL REFERENCES dbo.TeamCountReceipts(SubmissionID),
 ClientID uniqueidentifier NOT NULL, ItemID bigint NOT NULL REFERENCES dbo.CountSheetItems(ID),
 ReferenceID bigint NOT NULL REFERENCES dbo.Inventory(ID), PRIMARY KEY(SubmissionID,ClientID)
);
ALTER TABLE dbo.TeamCountEntries ADD CONSTRAINT FK_TeamReceipt
 FOREIGN KEY (SubmissionID) REFERENCES dbo.TeamCountReceipts(SubmissionID);
GO
CREATE VIEW dbo.MobileTeamWork AS
 SELECT CAST(4503599627370496 AS bigint)+CONVERT(bigint,a.Oid)*2+v.SideOffset WorkID,
 a.Oid AssignmentID, CONVERT(bit,1-v.SideOffset) SideA, s.ID SheetID,s.WarehouseID,
 w.Name Warehouse,s.CountSheetNo SheetNo,s.Name SheetName,s.Description,
 CONVERT(char(10),s.DateCounted,23) CountDate,ev.Name EventName,p.Name PairName,a.Location,a.Bin,
 e.Name LeaderName,t.LeaderAccount,a.OptimisticLockField AssignmentVersion,
 (SELECT COUNT(*) FROM dbo.AssignmentCounts ac WHERE ac.Assignment=a.Oid AND ac.GCRecord IS NULL) LineCount,
 STUFF((SELECT '|'+m.Name FROM dbo.CountTeamMembers cm JOIN dbo.Employees m ON m.ID=cm.Employee
   WHERE cm.Team=t.Oid AND cm.GCRecord IS NULL ORDER BY cm.Oid FOR XML PATH(''),TYPE).value('.','nvarchar(max)'),1,1,'') Members
 FROM dbo.CountTeamAssignments a
 JOIN dbo.CountSheets s ON s.ID=a.Sheet
 JOIN dbo.Warehouses w ON w.ID=s.WarehouseID
 JOIN dbo.StockCountEvents ev ON ev.Oid=s.StockCountEventID
 JOIN dbo.CountTeamPairs p ON p.Oid=a.Pair
 CROSS APPLY (VALUES (p.TeamA,0),(p.TeamB,1)) v(TeamID,SideOffset)
 JOIN dbo.CountTeams t ON t.Oid=v.TeamID
 JOIN dbo.Employees e ON e.ID=t.Leader
 JOIN dbo.PermissionPolicyUser u ON u.Oid=t.LeaderAccount
 WHERE a.GCRecord IS NULL AND a.Locked=0 AND ev.GCRecord IS NULL AND s.IsPosted=0
 AND ISNULL(s.IsInventoryLocked,0)=0 AND ISNULL(s.IsDeleted,0)=0 AND s.GCRecord IS NULL
 AND p.GCRecord IS NULL AND t.GCRecord IS NULL AND e.IsActive=1 AND u.IsActive=1 AND u.GCRecord IS NULL
 AND e.LoginName=u.UserName AND NULLIF(LTRIM(RTRIM(e.LoginName)),'') IS NOT NULL
 AND NOT EXISTS (
   SELECT 1 FROM dbo.CountTeams opposing WHERE opposing.Oid=CASE WHEN v.SideOffset=0 THEN p.TeamB ELSE p.TeamA END
   AND (opposing.LeaderAccount=t.LeaderAccount OR opposing.Leader=t.Leader OR opposing.GCRecord IS NOT NULL
   OR EXISTS (SELECT 1 FROM dbo.CountTeamMembers cm WHERE cm.GCRecord IS NULL AND
    ((cm.Team=t.Oid AND cm.Employee=opposing.Leader) OR (cm.Team=opposing.Oid AND cm.Employee=t.Leader)
     OR (cm.Team=t.Oid AND EXISTS (SELECT 1 FROM dbo.CountTeamMembers x
        WHERE x.Team=opposing.Oid AND x.Employee=cm.Employee AND x.GCRecord IS NULL))))));
GO
CREATE VIEW dbo.MobileTeamLines AS
 SELECT w.WorkID,w.LeaderAccount,w.SideA,w.AssignmentVersion,r.Oid ResultID,
 i.ID ItemID,i.ProductNo,i.Name ItemName,i.Description,u.Name UnitName,c.Name ConditionName,
 CONVERT(char(10),i.ExpiryDate,23) Expiry,i.UnitOfMeasureID UnitID,i.ConditionTypeID ConditionID,
 i.Code,i.OptimisticLockField LineVersion,h.RoundNo,h.ReviewNo,
 COALESCE(f.Quantity,q.Quantity) OwnQuantity,
 CONVERT(bit,CASE WHEN q.Round=h.RoundNo OR h.LastResolution>h.LastRecount THEN 0 ELSE 1 END) CanEnter
 FROM dbo.MobileTeamWork w
 JOIN dbo.AssignmentCounts r ON r.Assignment=w.AssignmentID AND r.GCRecord IS NULL
 JOIN dbo.CountSheetItems i ON i.ID=r.Item AND i.CountSheetID=w.SheetID AND i.GCRecord IS NULL
 LEFT JOIN dbo.UnitsOfMeasure u ON u.ID=i.UnitOfMeasureID
 LEFT JOIN dbo.ConditionTypes c ON c.ID=i.ConditionTypeID
 CROSS APPLY (SELECT ISNULL(SUM(CASE WHEN Action=0 THEN 1 ELSE 0 END),0)+1 RoundNo,COUNT(*) ReviewNo,
   ISNULL(MAX(CASE WHEN Action=3 THEN Sequence ELSE 0 END),0) LastResolution,
   ISNULL(MAX(CASE WHEN Action=0 THEN Sequence ELSE 0 END),0) LastRecount
   FROM dbo.TeamCountReviews WHERE Result=r.Oid AND GCRecord IS NULL) h
 OUTER APPLY (SELECT TOP 1 Quantity,Round FROM dbo.TeamCountEntries
   WHERE Result=r.Oid AND SideA=w.SideA AND GCRecord IS NULL ORDER BY Round DESC) q
 OUTER APPLY (SELECT TOP 1 Quantity FROM dbo.TeamCountReviews
   WHERE Result=r.Oid AND Action=CASE WHEN w.SideA=1 THEN 1 ELSE 2 END
   AND Round=q.Round AND GCRecord IS NULL ORDER BY Sequence DESC) f;
GO
CREATE VIEW dbo.MobileTeamCodes AS
 SELECT w.WorkID,w.LeaderAccount,i.ID ItemID,v.Code
 FROM dbo.MobileTeamWork w
 JOIN dbo.CountSheets s ON s.ID=w.SheetID
 JOIN dbo.AssignmentCounts r ON r.Assignment=w.AssignmentID AND r.GCRecord IS NULL
 JOIN dbo.CountSheetItems i ON i.ID=r.Item AND i.CountSheetID=w.SheetID AND i.GCRecord IS NULL
 JOIN dbo.Inventory v ON v.WarehouseID=w.WarehouseID AND v.GCRecord IS NULL AND v.IsActive=1
  AND (s.CycleCodeID IS NULL OR s.CycleCodeID=v.CycleCodeID)
  AND (w.Location IS NULL OR v.Location=w.Location)
  AND (w.Bin IS NULL OR v.Bin=w.Bin)
  AND ISNULL(v.Name,N'Name Missing')=i.Name
  AND ISNULL(v.Description,N'Description Missing')=ISNULL(i.Description,N'')
  AND (v.UnitOfMeasureID=i.UnitOfMeasureID OR (v.UnitOfMeasureID IS NULL AND i.UnitOfMeasureID IS NULL))
  AND (v.ConditionTypeID=i.ConditionTypeID OR (v.ConditionTypeID IS NULL AND i.ConditionTypeID IS NULL))
  AND (CONVERT(date,v.ExpiryDate)=CONVERT(date,i.ExpiryDate) OR (v.ExpiryDate IS NULL AND i.ExpiryDate IS NULL))
 WHERE NULLIF(LTRIM(RTRIM(i.Code)),'') IS NULL AND NULLIF(LTRIM(RTRIM(v.Code)),'') IS NOT NULL;
GO
CREATE PROCEDURE dbo.AcceptTeamCount
 @id uniqueidentifier,@user uniqueidentifier,@work bigint,@warehouse bigint,
 @account nvarchar(200),@device nvarchar(100),@revision varchar(64),@captured datetimeoffset,
 @hash binary(32),@lines xml
AS
BEGIN
 SET NOCOUNT ON;
 SET ANSI_NULLS ON;
SET QUOTED_IDENTIFIER ON;
SET ANSI_WARNINGS ON;
SET ARITHABORT ON;
SET ANSI_PADDING ON;
SET CONCAT_NULL_YIELDS_NULL ON;
SET NUMERIC_ROUNDABORT OFF;
SET XACT_ABORT ON;
 IF @@TRANCOUNT=0 THROW 51001,'Requires Bridge transaction',1;
 DECLARE @now datetime2=SYSUTCDATETIME();
 DECLARE @values TABLE(ItemID bigint PRIMARY KEY,Quantity decimal(38,18) NOT NULL);
 INSERT @values SELECT n.value('@id','bigint'),n.value('@qty','decimal(38,18)') FROM @lines.nodes('/lines/item') t(n);
 DECLARE @expected int=(SELECT COUNT(*) FROM dbo.MobileTeamLines WHERE WorkID=@work AND LeaderAccount=@user AND CanEnter=1);
 IF @expected=0 OR @expected<>(SELECT COUNT(*) FROM @values)
 OR EXISTS(SELECT 1 FROM @values WHERE Quantity<0 OR Quantity>922337203685477.5807 OR Quantity<>ROUND(Quantity,4))
 THROW 51001,'Invalid assignment lines',1;
 INSERT dbo.TeamCountReceipts(SubmissionID,WorkID,WarehouseID,AssignmentID,LeaderAccount,AccountID,Device,
   Revision,PayloadHash,Captured,ReceivedUtc,TeamRoster)
 SELECT @id,@work,@warehouse,AssignmentID,@user,@account,@device,@revision,@hash,@captured,@now,
   CONCAT(PairName,'|',SideA,'|',LeaderName,'|',Members)
 FROM dbo.MobileTeamWork WHERE WorkID=@work AND LeaderAccount=@user AND WarehouseID=@warehouse;
 IF @@ROWCOUNT<>1 THROW 51001,'Assignment changed',1;
 INSERT dbo.TeamCountEntries(Result,SubmissionID,LeaderAccount,Device,ReceivedUtc,SideA,Round,Quantity,OptimisticLockField)
 SELECT l.ResultID,@id,@user,@device,@now,l.SideA,l.RoundNo,v.Quantity,0
 FROM dbo.MobileTeamLines l JOIN @values v ON v.ItemID=l.ItemID
 WHERE l.WorkID=@work AND l.LeaderAccount=@user AND l.CanEnter=1;
 IF @@ROWCOUNT<>@expected THROW 51001,'Stale count',1;
 -- A new contribution can reuse a prepared item from another area. Never infer a source container.
 DECLARE @assignment int,@sheet bigint;
 SELECT @assignment=AssignmentID,@sheet=SheetID FROM dbo.MobileTeamWork
 WHERE WorkID=@work AND LeaderAccount=@user AND WarehouseID=@warehouse;
 DECLARE @added TABLE(ClientID uniqueidentifier PRIMARY KEY,RefID bigint NOT NULL,
    UnitID bigint NOT NULL,ConditionID bigint NOT NULL,Expiry date,Qty decimal(38,18) NOT NULL);
 INSERT @added SELECT n.value('@client','uniqueidentifier'),n.value('@ref','bigint'),
    n.value('@unit','bigint'),n.value('@condition','bigint'),n.value('@expiry','date'),
    n.value('@qty','decimal(38,18)') FROM @lines.nodes('/lines/add') t(n);
 IF EXISTS (SELECT 1 FROM @added)
 BEGIN
    IF EXISTS (SELECT 1 FROM @added a
        LEFT JOIN dbo.UnitsOfMeasure u ON u.ID=a.UnitID
        LEFT JOIN dbo.ConditionTypes c ON c.ID=a.ConditionID
        LEFT JOIN dbo.Inventory v ON v.ID=a.RefID AND v.WarehouseID=@warehouse
          AND v.IsActive=1 AND v.GCRecord IS NULL
        JOIN dbo.CountSheets s ON s.ID=@sheet
        WHERE u.Name IS NULL OR c.Name IS NULL OR v.ID IS NULL OR NULLIF(LTRIM(RTRIM(v.Name)),'') IS NULL
          OR (s.CycleCodeID IS NOT NULL AND (v.CycleCodeID IS NULL OR s.CycleCodeID<>v.CycleCodeID))
          OR a.Qty<0 OR a.Qty>922337203685477.5807 OR a.Qty<>ROUND(a.Qty,4))
        THROW 51001,'Invalid team addition',1;

    SELECT a.*,v.Name,ISNULL(v.Description,N'Description Missing') AS Descr,v.Code
    INTO #newLines FROM @added a JOIN dbo.Inventory v ON v.ID=a.RefID;
    IF EXISTS(SELECT 1 FROM #newLines GROUP BY Name,Descr,UnitID,ConditionID,Expiry HAVING COUNT(*)>1)
        THROW 51001,'Duplicate team item',1;
    DECLARE @map TABLE(ClientID uniqueidentifier PRIMARY KEY,ItemID bigint UNIQUE);
    INSERT @map
    SELECT n.ClientID,i.ID FROM #newLines n JOIN dbo.CountSheetItems i WITH(UPDLOCK,HOLDLOCK)
        ON i.CountSheetID=@sheet AND i.GCRecord IS NULL AND i.Name=n.Name AND ISNULL(i.Description,'')=n.Descr
        AND i.UnitOfMeasureID=n.UnitID AND i.ConditionTypeID=n.ConditionID
        AND (CONVERT(date,i.ExpiryDate)=n.Expiry OR (i.ExpiryDate IS NULL AND n.Expiry IS NULL));
    IF EXISTS (SELECT 1 FROM @map m JOIN dbo.AssignmentCounts r ON r.Item=m.ItemID
        WHERE r.Assignment=@assignment AND r.GCRecord IS NULL) THROW 51001,'Duplicate assignment line',1;

    MERGE dbo.CountSheetItems AS dest
    USING (SELECT n.*,s.OperatingCountry FROM #newLines n JOIN dbo.CountSheets s ON s.ID=@sheet
        WHERE NOT EXISTS(SELECT 1 FROM @map m WHERE m.ClientID=n.ClientID)) src
    ON 1=0 WHEN NOT MATCHED THEN INSERT
       (CountSheetID,Code,Name,Description,UnitOfMeasureID,ConditionTypeID,ExpiryDate,
        OperatingCountry,DateCreated,OptimisticLockField)
       VALUES(@sheet,src.Code,src.Name,src.Descr,src.UnitID,src.ConditionID,src.Expiry,
        src.OperatingCountry,@now,0)
    OUTPUT src.ClientID,inserted.ID INTO @map;
    INSERT dbo.AssignmentCounts(Assignment,Item,OptimisticLockField)
        SELECT @assignment,ItemID,0 FROM @map;
    INSERT dbo.TeamCountEntries(Result,SubmissionID,LeaderAccount,Device,ReceivedUtc,SideA,Round,Quantity,OptimisticLockField)
        SELECT l.ResultID,@id,@user,@device,@now,l.SideA,1,n.Qty,0
        FROM @map m JOIN #newLines n ON n.ClientID=m.ClientID
        JOIN dbo.MobileTeamLines l ON l.WorkID=@work AND l.ItemID=m.ItemID AND l.LeaderAccount=@user AND l.CanEnter=1;
    IF @@ROWCOUNT<>(SELECT COUNT(*) FROM @added) THROW 51001,'Incomplete addition',1;
    INSERT dbo.TeamCountAddedItems(SubmissionID,ClientID,ItemID,ReferenceID)
        SELECT @id,m.ClientID,m.ItemID,n.RefID FROM @map m JOIN #newLines n ON n.ClientID=m.ClientID;
 END;
END;
GO
GRANT SELECT ON dbo.MobileTeamWork TO MobileCountProcessor;
GRANT SELECT ON dbo.MobileTeamCodes TO MobileCountProcessor;
GRANT SELECT ON dbo.MobileTeamLines TO MobileCountProcessor;
GRANT SELECT ON dbo.TeamCountAddedItems TO MobileCountProcessor;
GRANT SELECT ON dbo.TeamCountReceipts TO MobileCountProcessor;
GRANT EXECUTE ON dbo.AcceptTeamCount TO MobileCountProcessor;
COMMIT;
