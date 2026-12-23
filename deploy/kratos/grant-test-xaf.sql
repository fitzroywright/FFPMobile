SET XACT_ABORT ON;
SET NOCOUNT ON;
IF DB_NAME()<>N'FFP' OR ISNULL(CONVERT(nvarchar(40),CONNECTIONPROPERTY('auth_scheme')),'')<>'KERBEROS'
 THROW 50001,'Expected Kerberos on the FFP test database.',1;
IF NOT EXISTS (SELECT 1 FROM sys.database_principals WHERE name=N'FFPMobile_FFP_Reader'
 AND type='S' AND sid=SUSER_SID(N'FFPMobile_FFP_Reader'))
 THROW 50002,'Expected the existing FFP test reader.',1;
DECLARE @id uniqueidentifier;
SELECT @id=u.Oid FROM dbo.PermissionPolicyUser u JOIN dbo.PermissionUsers p ON p.Oid=u.Oid
WHERE u.UserName=N'FWright' AND u.GCRecord IS NULL AND u.IsActive=1;
IF @@ROWCOUNT<>1 THROW 50003,'Expected one active FWright user.',1;
BEGIN TRANSACTION;
GRANT SELECT ON dbo.PermissionPolicyUser (Oid,IsActive,GCRecord) TO [FFPMobile_FFP_Reader];
GRANT SELECT ON dbo.PermissionUsers (Oid) TO [FFPMobile_FFP_Reader];
GRANT SELECT ON dbo.PermissionPolicyUserUsers_PermissionPolicyRoleRoles ([Users],Roles) TO [FFPMobile_FFP_Reader];
GRANT SELECT ON dbo.PermissionPolicyRole (Oid,GCRecord,IsAdministrative) TO [FFPMobile_FFP_Reader];
EXECUTE AS USER=N'FFPMobile_FFP_Reader';
IF NOT EXISTS (
 SELECT 1 FROM dbo.PermissionPolicyUser u
 JOIN dbo.PermissionUsers p ON p.Oid=u.Oid
 JOIN dbo.PermissionPolicyUserUsers_PermissionPolicyRoleRoles l ON l.[Users]=u.Oid
 JOIN dbo.PermissionPolicyRole r ON r.Oid=l.Roles
 WHERE u.Oid=@id AND u.IsActive=1 AND u.GCRecord IS NULL AND r.GCRecord IS NULL AND r.IsAdministrative=1)
 THROW 50004,'Active XAF administrator check failed.',1;
IF NOT EXISTS (SELECT 1 FROM dbo.Warehouses WHERE ID>0 AND (ShowInWarehouseReports=1 OR IsActive=1))
 THROW 50005,'No eligible FFP warehouses.',1;
REVERT;
COMMIT TRANSACTION;
PRINT 'FFP reader can verify the active administrator role.';
