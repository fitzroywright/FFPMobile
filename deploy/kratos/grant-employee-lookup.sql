SET NOCOUNT ON;
SET XACT_ABORT ON;
IF DB_NAME() <> 'FFP' OR NOT EXISTS (
    SELECT 1 FROM sys.database_principals WHERE name='FFPMobile_FFP_Reader'
      AND type='S' AND sid=SUSER_SID('FFPMobile_FFP_Reader'))
 THROW 50001,'Expected FFP test reader.',1;
BEGIN TRANSACTION;
GRANT SELECT ON dbo.PermissionPolicyUser (UserName) TO [FFPMobile_FFP_Reader];
GRANT SELECT ON dbo.Employees (LoginName,IsActive) TO [FFPMobile_FFP_Reader];
EXECUTE AS USER='FFPMobile_FFP_Reader';
SELECT TOP (0) u.Oid,u.UserName,e.LoginName
FROM dbo.PermissionPolicyUser u
JOIN dbo.PermissionUsers p ON p.Oid=u.Oid
JOIN dbo.Employees e ON e.LoginName=u.UserName
WHERE u.IsActive=1 AND u.GCRecord IS NULL AND e.IsActive=1;
REVERT;
COMMIT;
