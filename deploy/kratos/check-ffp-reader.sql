-- Run as the dedicated reader on FFP. No data or configuration changes.
SET NOCOUNT ON;
IF DB_NAME() <> N'FFP' THROW 50001, 'Expected the FFP test database.', 1;
IF ISNULL(IS_SRVROLEMEMBER('sysadmin'),1)<>0 OR ISNULL(IS_MEMBER('db_owner'),1)<>0
 THROW 50002, 'Use a dedicated reader without server or database ownership.', 1;

DECLARE @objects TABLE (obj sysname PRIMARY KEY);
INSERT @objects VALUES ('Inventory'),('Warehouses'),('UnitsOfMeasure'),
 ('InventoryCategories'),('InventorySubCategories'),('ConditionTypes'),('InventoryPurposes');
SELECT obj AS ObjectName,
 CASE WHEN HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','SELECT')=1 THEN 'OK' ELSE 'Missing' END AS [Read],
 CASE WHEN HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','UPDATE')=0
       AND HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','INSERT')=0
       AND HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','DELETE')=0
       AND HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','ALTER')=0
      THEN 'OK' ELSE 'Review' END AS NoWriteAccess
FROM @objects ORDER BY obj;
IF EXISTS (SELECT 1 FROM @objects WHERE ISNULL(HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','SELECT'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','UPDATE'),1)<>0
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','INSERT'),1)<>0
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','DELETE'),1)<>0
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.'+obj,'OBJECT','ALTER'),1)<>0)
 THROW 50003, 'Reader access requires review.', 1;
-- Compile the required count identifiers without retrieving stock.
IF ISNULL(HAS_PERMS_BY_NAME('dbo.CountSheetItems','OBJECT','SELECT','FirstCount','COLUMN'),1)<>0 THROW 50004, 'Unexpected access to count results.', 1;
SELECT TOP (0) s.CountSheetNo,l.Code FROM dbo.CountSheets s
 JOIN dbo.CountSheetItems l ON l.CountSheetID=s.ID;
PRINT 'FFP inventory and count reader checks passed.';
