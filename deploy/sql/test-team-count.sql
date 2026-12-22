-- Run from the mobile checkout with sqlcmd against a NEW, isolated LocalDB database.
:ON ERROR EXIT
IF DB_NAME() NOT LIKE 'FFPTeamFixture[_]%' OR SERVERPROPERTY('IsLocalDB') <> 1 THROW 51001,'LocalDB fixture only',1;
GO
CREATE ROLE MobileCountProcessor;
CREATE TABLE dbo.PermissionPolicyUser(Oid uniqueidentifier PRIMARY KEY,UserName nvarchar(80),IsActive bit,GCRecord int);
CREATE TABLE dbo.PermissionUsers(Oid uniqueidentifier PRIMARY KEY);
CREATE TABLE dbo.Employees(ID bigint PRIMARY KEY,LoginName nvarchar(80), Name nvarchar(80),IsActive bit);
CREATE TABLE dbo.Warehouses(ID bigint PRIMARY KEY,Name nvarchar(80));
CREATE TABLE dbo.CountSheets(ID bigint PRIMARY KEY,OperatingCountry uniqueidentifier,WarehouseID bigint,CountSheetNo bigint,Name nvarchar(100),
 Description nvarchar(500),DateCounted datetime,CycleCodeID bigint,IsPosted bit,IsInventoryLocked bit,IsDeleted bit,GCRecord int);
CREATE TABLE dbo.CountSheetItems(ID bigint IDENTITY(7,1) PRIMARY KEY,OperatingCountry uniqueidentifier, DateCreated datetime,CountSheetID bigint,ProductNo nvarchar(50),Name nvarchar(400),
 Description nvarchar(500),UnitOfMeasureID bigint,ConditionTypeID bigint,ExpiryDate datetime,
 OptimisticLockField int,GCRecord int,Code nvarchar(100));
CREATE TABLE dbo.Inventory(ID bigint IDENTITY PRIMARY KEY, WarehouseID bigint,GCRecord int,IsActive bit,CycleCodeID bigint,
 Location varchar(20),Bin varchar(20),Name nvarchar(400),Description nvarchar(500),UnitOfMeasureID bigint,
 ConditionTypeID bigint,ExpiryDate datetime,Code nvarchar(100));
CREATE TABLE dbo.UnitsOfMeasure(ID bigint PRIMARY KEY,Name nvarchar(80));
CREATE TABLE dbo.ConditionTypes(ID bigint PRIMARY KEY,Name nvarchar(80));
GO
:r $(ManagerSchema)
GO
:r deploy/sql/003-team-count.sql
GO
SET NOCOUNT ON;
DECLARE @a uniqueidentifier=NEWID(), @b uniqueidentifier=NEWID();
INSERT dbo.PermissionPolicyUser VALUES(@a,'leader1',1,NULL),(@b,'leader2',1,NULL);
INSERT dbo.PermissionUsers VALUES(@a),(@b);
INSERT dbo.Employees VALUES(1,'leader1','Leader 1',1),(2,'leader2','Leader 2',1),(3,NULL,'Counter',1);
INSERT dbo.Warehouses VALUES(1,'Warehouse');
INSERT dbo.StockCountEvents(Name,StartDate,EndDate) VALUES('Annual',GETDATE(),GETDATE());
INSERT dbo.CountSheets VALUES(5,NULL,1,123,'Stock',NULL,GETDATE(),NULL,0,0,0,NULL,1);
INSERT dbo.CountSheetItems VALUES(NULL,GETDATE(),5,NULL,'Rice','Bag',NULL,NULL,NULL,0,NULL,NULL);
INSERT dbo.CountTeams(Name,Leader,LeaderAccount) VALUES('Team A',1,@a),('Team B',2,@b);
INSERT dbo.CountTeamMembers(Team,Employee) VALUES(1,3);
INSERT dbo.CountTeamPairs(Name,TeamA,TeamB) VALUES('Pair 1',1,2);
INSERT dbo.CountTeamAssignments(Sheet,Pair,Location,Bin) VALUES(5,1,'Main','01'),(5,1,'Main','02');
INSERT dbo.AssignmentCounts(Assignment,Item) VALUES(1,7),(2,7);
IF (SELECT COUNT(*) FROM dbo.MobileTeamWork)<>4 THROW 51001,'Expected two pairs of work keys',1;
INSERT dbo.Inventory VALUES(1,NULL,1,NULL,'Main','01','Rice','Bag',NULL,NULL,NULL,'00042'),
 (1,NULL,1,NULL,'Main','02','Rice','Bag',NULL,NULL,NULL,'00056');
IF (SELECT COUNT(*) FROM dbo.MobileTeamCodes WHERE WorkID=4503599627370498 AND Code='00042')<>1 OR
 EXISTS(SELECT 1 FROM dbo.MobileTeamCodes WHERE WorkID=4503599627370498 AND Code='00056')
 THROW 51001,'Codes crossed bins',1;
DECLARE @id uniqueidentifier=NEWID(),@now datetimeoffset=SYSDATETIMEOFFSET();
BEGIN TRANSACTION;
EXEC dbo.AcceptTeamCount @id,@b,4503599627370499,1,'acct2','tablet','rev',@now,0x01,'<lines><item id="7" qty="42.125"/></lines>';
COMMIT;
IF NOT EXISTS (SELECT 1 FROM dbo.MobileTeamLines WHERE LeaderAccount=@b AND SideA=0 AND OwnQuantity=42.125 AND CanEnter=0)
 THROW 51001,'B first',1;
IF EXISTS (SELECT 1 FROM dbo.MobileTeamLines WHERE LeaderAccount=@a AND OwnQuantity IS NOT NULL)
 THROW 51001,'Blind count failed',1;
SET @id=NEWID();
BEGIN TRANSACTION;
EXEC dbo.AcceptTeamCount @id,@a,4503599627370498,1,'acct1','tablet','rev',@now,0x02,'<lines><item id="7" qty="0"/></lines>';
COMMIT;
IF NOT EXISTS (SELECT 1 FROM dbo.MobileTeamLines WHERE LeaderAccount=@a AND OwnQuantity=0 AND CanEnter=0)
 THROW 51001,'Zero failed',1;
INSERT dbo.TeamCountReviews(Result,Action,Reason,Supervisor,ReviewedUtc,Round,Sequence)
 VALUES(1,0,'Mismatch',@a,@now,1,1);
IF (SELECT COUNT(*) FROM dbo.MobileTeamLines WHERE RoundNo=2 AND CanEnter=1 AND OwnQuantity IS NOT NULL)<>2
 THROW 51001,'Recount restoration failed',1;
SET @id=NEWID();
BEGIN TRANSACTION;
EXEC dbo.AcceptTeamCount @id,@a,4503599627370498,1,'acct1','tablet','rev2',@now,0x03,'<lines><item id="7" qty="42.125"/></lines>';
COMMIT;
IF (SELECT COUNT(*) FROM dbo.TeamCountEntries)<>3 THROW 51001,'History lost',1;
IF EXISTS(SELECT 1 FROM dbo.MobileTeamLines WHERE WorkID=4503599627370498 AND (CanEnter=1 OR OwnQuantity<>42.125)) THROW 51001,'Bad recount',1;
UPDATE dbo.CountTeamAssignments SET Locked=1 WHERE Oid=1;
IF (SELECT COUNT(*) FROM dbo.MobileTeamWork)<>2 THROW 51001,'Lock failed',1;
UPDATE dbo.CountSheets SET IsPosted=1;
IF EXISTS(SELECT 1 FROM dbo.MobileTeamWork) THROW 51001,'Posted sheet visible',1;
PRINT 'Team fixture passed';
