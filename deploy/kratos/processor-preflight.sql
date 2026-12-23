SET NOCOUNT ON;
SET XACT_ABORT ON;
IF DB_NAME()<>'FFP' OR ISNULL(CONVERT(nvarchar(40),CONNECTIONPROPERTY('auth_scheme')),'')<>'KERBEROS'
 THROW 50101,'FFP and Kerberos required',1;
IF ISNULL(SERVERPROPERTY('IsIntegratedSecurityOnly'),1)<>0 OR ISNULL(HAS_PERMS_BY_NAME(NULL,NULL,'ALTER ANY LOGIN'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME(DB_NAME(),'DATABASE','ALTER ANY USER'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME('MobileCountProcessor','ROLE','ALTER'),0)<>1
 THROW 50102,'SQL provisioning rights or count role unavailable',1;
IF SUSER_ID('FFPMobile_FFP_TeamProcessor') IS NOT NULL OR DATABASE_PRINCIPAL_ID('FFPMobile_FFP_TeamProcessor') IS NOT NULL
 THROW 50103,'Processor exists. No changes made.',1;
IF OBJECT_ID('dbo.AcceptTeamCount','P') IS NULL OR OBJECT_ID('dbo.MobileTeamWork','V') IS NULL
 THROW 50104,'FFP team processing objects missing',1;
PRINT 'FFP team processor preflight passed';
