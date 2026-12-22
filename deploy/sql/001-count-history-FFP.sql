-- Apply once with sqlcmd -b. Only the designated FFP test database is authorized.
SET ANSI_NULLS ON;
SET QUOTED_IDENTIFIER ON;
SET XACT_ABORT ON;
IF DB_NAME() <> N'FFP' THROW 51000, 'Expected FFP test database', 1;
BEGIN TRANSACTION;
CREATE TABLE dbo.CountSheetSubmissions (
    ID uniqueidentifier NOT NULL PRIMARY KEY,
    CountSheetID bigint NOT NULL REFERENCES dbo.CountSheets(ID),
    WarehouseID bigint NOT NULL,
    SubmissionNumber bigint NOT NULL CHECK (SubmissionNumber > 0),
    SubmittedBy nvarchar(256) NOT NULL,
    DeviceID nvarchar(128) NOT NULL,
    SubmittedDate datetime2(7) NOT NULL DEFAULT SYSUTCDATETIME(),
    CapturedAt datetimeoffset NOT NULL,
    Revision varchar(64) NOT NULL,
    PayloadHash binary(32) NOT NULL,
    DemoData bit NOT NULL,
    UNIQUE (CountSheetID,SubmissionNumber),
    UNIQUE (CountSheetID,Revision)
);
CREATE TABLE dbo.CountSheetSubmissionItems (
    ID bigint IDENTITY PRIMARY KEY,
    SubmissionID uniqueidentifier NOT NULL REFERENCES dbo.CountSheetSubmissions(ID),
    CountSheetItemID bigint NOT NULL,
    ClientID uniqueidentifier NULL,
    Quantity money NOT NULL CHECK (Quantity >= 0),
    Code nvarchar(100), Name nvarchar(400), Description nvarchar(500),
    UnitOfMeasureID bigint, ConditionTypeID bigint, ExpiryDate datetime,
    UNIQUE (SubmissionID,CountSheetItemID)
);
-- Store item identity by value so later Manager edits cannot rewrite history.
CREATE UNIQUE INDEX UX_SubmissionClient ON dbo.CountSheetSubmissionItems(SubmissionID,ClientID) WHERE ClientID IS NOT NULL;
GO
CREATE PROCEDURE dbo.AcceptMobileCount
    @id uniqueidentifier, @sheet bigint, @warehouse bigint, @prior bigint,
    @actor nvarchar(256), @device nvarchar(128), @revision varchar(64),
    @hash binary(32), @captured datetimeoffset, @demo bit, @lines xml
AS
BEGIN
    SET NOCOUNT ON;
    SET XACT_ABORT ON;
    IF @@TRANCOUNT = 0 THROW 51001,'Requires a transaction',1;
    IF NOT EXISTS (SELECT 1 FROM dbo.CountSheets WITH(UPDLOCK,HOLDLOCK)
        WHERE ID=@sheet AND WarehouseID=@warehouse AND IsPosted=0 AND ISNULL(IsDeleted,0)=0 AND GCRecord IS NULL)
        THROW 51001,'Sheet unavailable',1;
    IF @prior <> (SELECT COUNT_BIG(*) FROM dbo.CountSheetSubmissions WITH(UPDLOCK,HOLDLOCK) WHERE CountSheetID=@sheet)
        THROW 51001,'Stale submission',1;

    CREATE TABLE #counts (Item bigint PRIMARY KEY, Qty money NOT NULL, Client uniqueidentifier);
    INSERT #counts(Item,Qty)
        SELECT n.value('@id','bigint'),n.value('@q','money') FROM @lines.nodes('/sheet/item') t(n);
    IF EXISTS(SELECT 1 FROM #counts a LEFT JOIN dbo.CountSheetItems b ON b.ID=a.Item
        AND b.CountSheetID=@sheet AND b.GCRecord IS NULL WHERE b.ID IS NULL)
        OR EXISTS(SELECT 1 FROM dbo.CountSheetItems b WITH(UPDLOCK,HOLDLOCK)
        LEFT JOIN #counts a ON b.ID=a.Item WHERE b.CountSheetID=@sheet AND b.GCRecord IS NULL AND a.Item IS NULL)
        THROW 51001,'Line set changed',1;

    INSERT dbo.CountSheetSubmissions(ID,CountSheetID,WarehouseID,SubmissionNumber,SubmittedBy,DeviceID,
        Revision,PayloadHash,CapturedAt,DemoData)
    VALUES(@id,@sheet,@warehouse,@prior+1,@actor,@device,@revision,@hash,@captured,@demo);

    -- Insert only. Resolve client IDs using OUTPUT without assigning mobile IDs to ERP rows.
    MERGE dbo.CountSheetItems AS dest
    USING (SELECT n.value('@client','uniqueidentifier') Client,n.value('@q','money') Qty,
        n.value('@unit','bigint') UnitID,n.value('@condition','bigint') ConditionID,
        n.value('@expiry','date') Expiry,n.value('@name','nvarchar(400)') ItemName,
        n.value('@description','nvarchar(500)') Descr,n.value('@code','nvarchar(100)') Code,
        s.OperatingCountry
        FROM @lines.nodes('/sheet/added') t(n) CROSS JOIN dbo.CountSheets s WHERE s.ID=@sheet) AS src
    ON 1=0 WHEN NOT MATCHED THEN
        INSERT (CountSheetID,Code,Name,Description,UnitOfMeasureID,ConditionTypeID,ExpiryDate,
            OperatingCountry,DateCreated,OptimisticLockField)
        VALUES (@sheet,src.Code,src.ItemName,src.Descr,src.UnitID,src.ConditionID,src.Expiry,
            src.OperatingCountry,SYSUTCDATETIME(),0)
        OUTPUT inserted.ID,src.Qty,src.Client INTO #counts(Item,Qty,Client);

    IF NOT EXISTS (SELECT 1 FROM #counts) THROW 51001,'No quantities',1;
    INSERT dbo.CountSheetSubmissionItems(SubmissionID,CountSheetItemID,ClientID,Quantity,Code,Name,
        Description,UnitOfMeasureID,ConditionTypeID,ExpiryDate)
    SELECT @id,l.ID,c.Client,c.Qty,l.Code,l.Name,l.Description,l.UnitOfMeasureID,l.ConditionTypeID,l.ExpiryDate
    FROM #counts c JOIN dbo.CountSheetItems l ON l.ID=c.Item AND l.CountSheetID=@sheet AND l.GCRecord IS NULL;
    IF @@ROWCOUNT <> (SELECT COUNT(*) FROM #counts) THROW 51001,'Missing count item',1;

    -- Legacy projection only. History above is authoritative for mobile submissions.
    IF @prior=0
        UPDATE l SET FirstCount=c.Qty,FinalCount=c.Qty,OptimisticLockField=ISNULL(l.OptimisticLockField,0)+1
        FROM dbo.CountSheetItems l JOIN #counts c ON l.ID=c.Item WHERE l.CountSheetID=@sheet;
    ELSE
        UPDATE l SET SecondCount=c.Qty,FinalCount=c.Qty,OptimisticLockField=ISNULL(l.OptimisticLockField,0)+1
        FROM dbo.CountSheetItems l JOIN #counts c ON l.ID=c.Item WHERE l.CountSheetID=@sheet;
END;
GO
CREATE ROLE MobileCountProcessor;
GRANT EXECUTE ON dbo.AcceptMobileCount TO MobileCountProcessor;
GRANT SELECT ON dbo.CountSheetSubmissions TO MobileCountProcessor;
GRANT SELECT ON dbo.CountSheetSubmissionItems TO MobileCountProcessor;
GRANT SELECT ON dbo.CountSheets TO MobileCountProcessor;
GRANT SELECT ON dbo.CountSheetItems TO MobileCountProcessor;
GRANT SELECT ON dbo.Inventory TO MobileCountProcessor;
GRANT SELECT ON dbo.Warehouses TO MobileCountProcessor;
GRANT SELECT ON dbo.UnitsOfMeasure TO MobileCountProcessor;
GRANT SELECT ON dbo.ConditionTypes TO MobileCountProcessor;
DENY INSERT, UPDATE, DELETE ON SCHEMA::dbo TO MobileCountProcessor;
CREATE USER MobileCountTest WITHOUT LOGIN;
ALTER ROLE MobileCountProcessor ADD MEMBER MobileCountTest;
COMMIT;
GO
