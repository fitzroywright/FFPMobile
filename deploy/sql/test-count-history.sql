SET NOCOUNT ON;
SET XACT_ABORT ON;
IF DB_NAME()<>'FFP' THROW 51100,'Wrong database',1;
BEGIN TRANSACTION;
INSERT dbo.CountSheets(Name,WarehouseID,IsPosted,IsDeleted) VALUES(N'FFP rollback fixture',2,0,0);
DECLARE @sheet bigint=SCOPE_IDENTITY(),@warehouse bigint=2,@item bigint,@prior bigint=0,@id uniqueidentifier,@lines xml,@hash binary(32)=0x01,@rev varchar(64),@ts datetimeoffset=SYSDATETIMEOFFSET(),@qty money,@client uniqueidentifier=NEWID();
INSERT dbo.CountSheetItems(CountSheetID,Name) VALUES(@sheet,N'FFP test line');
EXECUTE AS USER='MobileCountTest';
SELECT @item=ID FROM dbo.CountSheetItems WHERE CountSheetID=@sheet AND GCRecord IS NULL;
IF @@ROWCOUNT<>1 OR EXISTS(SELECT 1 FROM dbo.CountSheetSubmissions WHERE CountSheetID=@sheet) THROW 51100,'Fixture precondition',1;
WHILE @prior<4
BEGIN
 SET @qty=CASE @prior WHEN 0 THEN 42 WHEN 1 THEN 45 WHEN 2 THEN 44.1234 ELSE 0 END;
 SET @id=NEWID(); SET @rev=CONVERT(varchar(64),NEWID());
 SET @lines=(SELECT ID as [@id],@qty as [@q] FROM dbo.CountSheetItems WHERE CountSheetID=@sheet AND GCRecord IS NULL FOR XML PATH('item'),ROOT('sheet'),TYPE);
 IF @prior=0
 BEGIN
 DECLARE @unit bigint=(SELECT MIN(ID) FROM dbo.UnitsOfMeasure),@condition bigint=(SELECT MIN(ID) FROM dbo.ConditionTypes);
 SET @lines.modify('insert <added client="{sql:variable("@client")}" name="Rollback fixture" unit="{sql:variable("@unit")}" condition="{sql:variable("@condition")}" q="42" /> as last into (/sheet)[1]');
 END;
 EXEC dbo.AcceptMobileCount @id,@sheet,@warehouse,@prior,N'rollback-test',N'rollback-device',@rev,@hash,@ts,1,@lines;
 SELECT s.SubmissionNumber,i.Quantity,l.FirstCount,l.SecondCount,l.FinalCount
 FROM dbo.CountSheetSubmissionItems i JOIN dbo.CountSheetSubmissions s ON s.ID=i.SubmissionID
 JOIN dbo.CountSheetItems l ON l.ID=i.CountSheetItemID WHERE s.ID=@id AND l.ID=@item;
 IF NOT EXISTS (SELECT 1 FROM dbo.CountSheetItems WHERE ID=@item AND FirstCount=42 AND FinalCount=@qty AND (@prior=0 OR SecondCount=@qty)) THROW 51101,'Projection failed',1;
 SET @prior+=1;
END;
IF (SELECT COUNT(*) FROM dbo.CountSheetSubmissionItems i JOIN dbo.CountSheetSubmissions s ON s.ID=i.SubmissionID WHERE s.CountSheetID=@sheet)<>8 THROW 51101,'History failed',1;
IF HAS_PERMS_BY_NAME('dbo.Inventory','OBJECT','UPDATE')<>0 THROW 51101,'Inventory access',1;
REVERT;
ROLLBACK;
