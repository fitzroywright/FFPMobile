-- FFP test only, after the review and assignment migrations.
SET XACT_ABORT ON;
SET QUOTED_IDENTIFIER ON;
SET ANSI_NULLS ON;
IF DB_NAME()<>N'FFP' OR COL_LENGTH('dbo.CountSheets','StockCountEventID') IS NULL
 THROW 51000,'Check database and count team migration',1;
BEGIN TRANSACTION;
DECLARE @old nvarchar(max)=OBJECT_DEFINITION(OBJECT_ID('dbo.AcceptMobileCount'));
DECLARE @pattern nvarchar(200)='WHERE ID=@sheet AND WarehouseID=@warehouse AND IsPosted=0';
IF @old IS NULL OR CHARINDEX(@pattern,@old)=0 OR CHARINDEX('StockCountEventID',@old)>0
 THROW 51001,'Unknown or already protected procedure',1;
DECLARE @new nvarchar(max)=REPLACE(REPLACE(@old,'CREATE PROCEDURE','ALTER PROCEDURE'),
 @pattern,@pattern+' AND StockCountEventID IS NULL');
EXEC sys.sp_executesql @new;
DECLARE @view nvarchar(max)=OBJECT_DEFINITION(OBJECT_ID('dbo.MobileCountStatus'));
IF @view IS NULL OR CHARINDEX('WHERE s.GCRecord IS NULL',@view)=0
 THROW 51001,'Review mobile count status definition',1;
SET @new=REPLACE(REPLACE(@view,'CREATE VIEW','ALTER VIEW'),
 'WHERE s.GCRecord IS NULL','WHERE s.StockCountEventID IS NULL AND s.GCRecord IS NULL');
EXEC sys.sp_executesql @new;
COMMIT;
GO