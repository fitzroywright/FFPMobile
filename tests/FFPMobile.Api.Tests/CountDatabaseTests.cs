using System.Data;
using FFPMobile.FfpManagerBridge;
using Microsoft.Data.SqlClient;
using Xunit;

namespace FFPMobile.Tests;

public sealed class CountDatabaseTests
{
    private sealed class FfpFactAttribute : FactAttribute
    {
        public FfpFactAttribute()
        {
            if (Environment.GetEnvironmentVariable("FFP_TEAM_ROLLBACK_TEST")!="1")
                Skip="Explicitly opt in to the FFP test database transaction.";
        }
    }

    [FfpFact]
    [Trait("Category","FfpIntegration")]
    public async Task RestrictedTeamTransaction()
    {
        const string setup="""
DECLARE @sheet bigint,@wh bigint,@assignment int,@a uniqueidentifier,@b uniqueidentifier,
 @leadA bigint,@leadB bigint,@pair int,@teamA int,@teamB int,@event int,
 @item bigint,@ref bigint,@unit bigint,@condition bigint,@now datetimeoffset=SYSDATETIMEOFFSET();
SELECT TOP 1 @leadA=e.ID,@a=u.Oid FROM dbo.Employees e JOIN dbo.PermissionPolicyUser u ON u.UserName=e.LoginName JOIN dbo.PermissionUsers p ON p.Oid=u.Oid WHERE u.IsActive=1 AND e.IsActive=1 AND u.GCRecord IS NULL ORDER BY e.ID;
SELECT TOP 1 @leadB=e.ID,@b=u.Oid FROM dbo.Employees e JOIN dbo.PermissionPolicyUser u ON u.UserName=e.LoginName JOIN dbo.PermissionUsers p ON p.Oid=u.Oid WHERE u.IsActive=1 AND e.IsActive=1 AND u.GCRecord IS NULL AND e.ID<>@leadA AND u.Oid<>@a ORDER BY e.ID;
SELECT TOP 1 @ref=i.ID,@wh=i.WarehouseID,@unit=u.ID,@condition=c.ID FROM dbo.Inventory i
 JOIN dbo.Warehouses w ON w.ID=i.WarehouseID JOIN dbo.UnitsOfMeasure u ON u.ID=i.UnitOfMeasureID
 JOIN dbo.ConditionTypes c ON c.ID=i.ConditionTypeID
 WHERE i.IsActive=1 AND i.GCRecord IS NULL AND i.Name IS NOT NULL AND i.Code IS NOT NULL AND i.Description IS NOT NULL
 AND u.Name IS NOT NULL AND c.Name IS NOT NULL AND i.WarehouseID=2 ORDER BY i.ID;
IF @ref IS NULL OR @b IS NULL THROW 51001,'No suitable reference',1;
INSERT dbo.StockCountEvents(Name,StartDate,EndDate) VALUES('Integration rollback',GETDATE(),GETDATE());
SET @event=SCOPE_IDENTITY();
INSERT dbo.CountSheets(StockCountEventID,WarehouseID,Name,DateCounted,IsPosted,IsInventoryLocked,IsDeleted,CountSheetNo)
 VALUES(@event,@wh,'Rollback verification',GETDATE(),0,0,0,-9999);
SET @sheet=SCOPE_IDENTITY();
INSERT dbo.CountSheetItems(CountSheetID,Name,Description,UnitOfMeasureID,ConditionTypeID,Code)
 VALUES(@sheet,'Controlled check','Temporary',@unit,@condition,'00077');
SET @item=SCOPE_IDENTITY();
INSERT dbo.CountTeams(Name,Leader,LeaderAccount) VALUES('A',@leadA,@a);
SET @teamA=SCOPE_IDENTITY();
INSERT dbo.CountTeams(Name,Leader,LeaderAccount) VALUES('B',@leadB,@b);
SET @teamB=SCOPE_IDENTITY();
INSERT dbo.CountTeamPairs(Name,TeamA,TeamB) VALUES('Pair',@teamA,@teamB);
SET @pair=SCOPE_IDENTITY();
INSERT dbo.CountTeamAssignments(Sheet,Pair,Location,Bin) VALUES(@sheet,@pair,'Test','01');
SET @assignment=SCOPE_IDENTITY();
INSERT dbo.AssignmentCounts(Assignment,Item) VALUES(@assignment,@item);
""";
        var cfg=new SqlConnectionStringBuilder {
            DataSource="tcp:jmdb01.fftpj.local,1433",InitialCatalog="FFP",IntegratedSecurity=true,
            Encrypt=SqlConnectionEncryptOption.Mandatory,TrustServerCertificate=true,
            Pooling=false, ConnectTimeout=8,ApplicationName="FFP team rollback verification"
        };
        await using var db=new SqlConnection(cfg.ConnectionString);
        await db.OpenAsync();
        Assert.Equal("FFP",db.Database);
        await using var tx=(SqlTransaction)await db.BeginTransactionAsync(IsolationLevel.Serializable);
        try
        {
            using var cmd=db.CreateCommand();
            cmd.Transaction=tx;
            cmd.CommandText="SET NOCOUNT ON; SET XACT_ABORT ON; SET QUOTED_IDENTIFIER ON; "+
                setup+" SELECT @a,@b,@assignment,@wh,@item,@ref,@unit,@condition;";
            Guid a,b;
            int assignment;
            long wh,item,reference,unit,condition;
            await using(var r=await cmd.ExecuteReaderAsync())
            {
                Assert.True(await r.ReadAsync());
                a=r.GetGuid(0); b=r.GetGuid(1); assignment=r.GetInt32(2);
                wh=r.GetInt64(3); item=r.GetInt64(4); reference=r.GetInt64(5);
                unit=r.GetInt64(6); condition=r.GetInt64(7);
            }
            cmd.CommandText="EXECUTE AS USER='MobileCountTest'; SELECT HAS_PERMS_BY_NAME('dbo.Inventory','OBJECT','UPDATE')";
            Assert.Equal(0,await cmd.ExecuteScalarAsync());
            var sideA=SqlCountProcessing.WorkId(assignment,true);
            var sideB=SqlCountProcessing.WorkId(assignment,false);
            var ct=CancellationToken.None;
            var actor=new CountActor(new("rollback-test",Guid.NewGuid(),Guid.NewGuid()),"fixture");
            await Assert.ThrowsAsync<CountDenied>(()=>SqlCountProcessing.ReadTeam(db,tx,a,wh,sideB,false,ct));
            await Assert.ThrowsAsync<CountDenied>(()=>SqlCountProcessing.ReadTeam(db,tx,b,wh+1,sideB,false,ct));
            var original=await SqlCountProcessing.ReadTeam(db,tx,b,wh,sideB,true,ct);
            var product=original.Catalogue!.Single(i=>i.Id==reference);
            var client=Guid.NewGuid();
            var data=new CountSubmission(1,Guid.NewGuid(),wh,sideB,original.StageId!,original.Revision!,false,
                DateTimeOffset.UtcNow,[new(item,"42.125")],[new(client,reference,product.Code,product.Name,
                    product.Description,unit,condition,null,"8.25")]);
            var result=await SqlCountProcessing.WriteTeam(db,tx,b,actor,data,20000,ct);
            var retry=await SqlCountProcessing.WriteTeam(db,tx,b,actor,data,20000,ct);
            Assert.Equal(result.AddedIds[client],retry.AddedIds[client]);
            Assert.Equal(result.ProcessedAt,retry.ProcessedAt);
            await Assert.ThrowsAsync<CountConflict>(()=>SqlCountProcessing.WriteTeam(db,tx,b,actor,
                data with {SubmissionId=Guid.NewGuid()},20000,ct));
            var current=await SqlCountProcessing.ReadTeam(db,tx,b,wh,sideB,false,ct);
            Assert.False(current.CanSubmit);
            Assert.Equal("8.25",current.Previous![result.AddedIds[client]]);
            Assert.Equal("42.125",current.Previous[item]);
            var opposite=await SqlCountProcessing.ReadTeam(db,tx,a,wh,sideA,false,ct);
            Assert.Empty(opposite.Previous!);
            Assert.Equal(2,opposite.Items.Count);
            cmd.CommandText="REVERT";
            await cmd.ExecuteNonQueryAsync();
        }
        finally { if(tx.Connection!=null) await tx.RollbackAsync(); }
    }
}