SET NOCOUNT ON;
SET XACT_ABORT ON;
IF DB_NAME()<>N'FFP' OR ISNULL(CONVERT(nvarchar(40),CONNECTIONPROPERTY('auth_scheme')),'')<>'KERBEROS'
 THROW 50001,'FFP and integrated Kerberos are required.',1;
IF ISNULL(SERVERPROPERTY('IsIntegratedSecurityOnly'),1)<>0
 THROW 50002,'SQL logins disabled. Use an approved service identity instead.',1;
IF ISNULL(HAS_PERMS_BY_NAME(NULL,NULL,'ALTER ANY LOGIN'),0)<>1 OR ISNULL(HAS_PERMS_BY_NAME(DB_NAME(),'DATABASE','ALTER ANY USER'),0)<>1
 THROW 50003,'SQL administrator required to provision a login and database user.',1;
IF SUSER_ID(N'FFPMobile_FFP_Reader') IS NOT NULL OR DATABASE_PRINCIPAL_ID(N'FFPMobile_FFP_Reader') IS NOT NULL
 THROW 50004,'Reader already exists. No credentials were changed.',1;
IF EXISTS (SELECT 1 FROM (VALUES ('Inventory'),('InventoryCategories'),('InventorySubCategories'),
 ('InventoryPurposes'),('UnitsOfMeasure'),('ConditionTypes'),('Warehouses'),('CountSheets'),('CountSheetItems')) AS r(n)
 WHERE OBJECT_ID('dbo.'+n) IS NULL)
 THROW 50005,'Required FFP objects are missing or inaccessible.',1;
IF COL_LENGTH('dbo.CountSheetItems','Code') IS NULL OR COL_LENGTH('dbo.Inventory','Location') IS NULL
 OR COL_LENGTH('dbo.Inventory','Bin') IS NULL
 THROW 50006,'Check FFP inventory and count schema before provisioning.',1;
PRINT 'FFP reader preflight passed.';
