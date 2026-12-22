-- Apply once after 001 on FFP test. Never grant direct table writes.
SET XACT_ABORT ON;
SET ANSI_NULLS ON;
SET QUOTED_IDENTIFIER ON;
IF DB_NAME()<>N'FFP' THROW 51000,'Expected FFP test database',1;
BEGIN TRANSACTION;
CREATE TABLE dbo.CountSheetSubmissionReturns (
    SubmissionID uniqueidentifier PRIMARY KEY REFERENCES dbo.CountSheetSubmissions(ID),
    ReturnedBy nvarchar(256) NOT NULL,
    DeviceID nvarchar(128) NOT NULL,
    ReturnedUtc datetime2(7) NOT NULL DEFAULT SYSUTCDATETIME(),
    Reason nvarchar(400) NOT NULL
);
GO
CREATE VIEW dbo.MobileCountStatus AS
SELECT s.ID AS SheetID, s.WarehouseID, s.CountSheetNo,
       CONVERT(bit,ISNULL(s.IsInventoryLocked,0)) AS Locked, s.IsPosted,
       a.ID AS SubmissionID, ISNULL(a.SubmissionNumber,0) AS SubmissionNumber,
       r.Reason, r.ReturnedUtc, a.DemoData
FROM dbo.CountSheets s
OUTER APPLY (SELECT TOP (1) h.ID,h.SubmissionNumber,h.DemoData
             FROM dbo.CountSheetSubmissions h WHERE h.CountSheetID=s.ID
             ORDER BY h.SubmissionNumber DESC) a
LEFT JOIN dbo.CountSheetSubmissionReturns r ON r.SubmissionID=a.ID
WHERE s.GCRecord IS NULL AND ISNULL(s.IsDeleted,0)=0;
GO
CREATE PROCEDURE dbo.ReturnMobileCount
    @submission uniqueidentifier, @sheet bigint, @warehouse bigint,
    @actor nvarchar(256), @device nvarchar(128), @reason nvarchar(400), @demo bit
AS
BEGIN
    SET NOCOUNT ON;
    SET XACT_ABORT ON;
    BEGIN TRANSACTION;
    DECLARE @resource nvarchar(255)=CONCAT('FFP:CountSheet:',@sheet), @result int;
    EXEC @result=sys.sp_getapplock @Resource=@resource,@LockMode='Exclusive',
        @LockOwner='Transaction',@LockTimeout=5000;
    IF @result<0 THROW 51002,'Busy',1;
    IF NOT EXISTS (SELECT 1 FROM dbo.MobileCountStatus WITH (HOLDLOCK)
        WHERE SheetID=@sheet AND WarehouseID=@warehouse AND IsPosted=0 AND Locked=0
          AND SubmissionID=@submission AND DemoData=@demo)
        THROW 51001,'Sheet unavailable or submission superseded',1;
    IF EXISTS (SELECT 1 FROM dbo.CountSheetSubmissionReturns WHERE SubmissionID=@submission)
    BEGIN
        IF NOT EXISTS (SELECT 1 FROM dbo.CountSheetSubmissionReturns
            WHERE SubmissionID=@submission AND ReturnedBy=@actor AND DeviceID=@device AND Reason=@reason)
            THROW 51001,'Already returned',1;
    END
    ELSE
        INSERT dbo.CountSheetSubmissionReturns(SubmissionID,ReturnedBy,DeviceID,Reason)
            VALUES (@submission,@actor,@device,@reason);
    COMMIT;
END;
GO
-- Protect existing installations as well as new ones without changing any ERP row.
DECLARE @old nvarchar(max)=OBJECT_DEFINITION(OBJECT_ID('dbo.AcceptMobileCount'));
IF @old IS NULL OR CHARINDEX('AND IsPosted=0 AND ISNULL(IsDeleted,0)=0',@old)=0
    THROW 51003,'Check the version of AcceptMobileCount before upgrading',1;
DECLARE @new nvarchar(max)=REPLACE(REPLACE(@old,'CREATE PROCEDURE','ALTER PROCEDURE'),
    'AND IsPosted=0 AND ISNULL(IsDeleted,0)=0','AND IsPosted=0 AND ISNULL(IsInventoryLocked,0)=0 AND ISNULL(IsDeleted,0)=0');
IF @new=@old THROW 51003,'Count processor upgrade failed',1;
EXEC sys.sp_executesql @new;
GRANT SELECT ON dbo.MobileCountStatus TO MobileCountProcessor;
GRANT EXECUTE ON dbo.ReturnMobileCount TO MobileCountProcessor;
COMMIT;
GO
