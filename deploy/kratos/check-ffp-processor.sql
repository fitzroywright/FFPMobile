IF DB_NAME()<>'FFP' OR USER_NAME()<>'FFPMobile_FFP_TeamProcessor'
 OR ISNULL(IS_ROLEMEMBER('MobileCountProcessor'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.AcceptTeamCount','OBJECT','EXECUTE'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.MobileTeamWork','OBJECT','SELECT'),0)<>1
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.AcceptMobileCount','OBJECT','EXECUTE'),1)<>0
 OR ISNULL(HAS_PERMS_BY_NAME('dbo.ReturnMobileCount','OBJECT','EXECUTE'),1)<>0
 OR EXISTS (SELECT 1 FROM (VALUES ('Inventory'),('CountSheets'),('CountSheetItems')) o(n)
 CROSS JOIN (VALUES ('INSERT'),('UPDATE'),('DELETE'),('ALTER')) p(n)
 WHERE ISNULL(HAS_PERMS_BY_NAME('dbo.'+o.n,'OBJECT',p.n),1)<>0)
 THROW 50105,'Unexpected processor grants',1;
PRINT 'FFP processor permission check passed';
