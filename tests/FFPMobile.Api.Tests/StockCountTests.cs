using FFPMobile.FfpManagerBridge;
using Xunit;

namespace FFPMobile.Tests;

public sealed class StockCountTests
{
    [Fact]
    public void Return_invalidates_offline_drafts_and_locks_override_return()
    {
        var state=new CountState(1,2,"002",false,false,Guid.NewGuid(),1,null,null);
        Assert.Equal("Submitted",state.Status);
        Assert.Equal("revision",state.Revision("revision"));
        var returned=state with { ReturnedUtc=DateTimeOffset.UtcNow,Reason="Verify units" };
        Assert.Equal("Returned",returned.Status);
        Assert.NotEqual("revision",returned.Revision("revision"));
        Assert.Equal(returned.Revision("revision"),returned.Revision("revision"));
        Assert.Equal("Posted",(returned with { Posted=true }).Status);
        Assert.Equal("Locked",(returned with { Locked=true }).Status);
    }
    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    [InlineData(2)]
    [InlineData(500)]
    public void CountDestinationsFollowAcceptedSheetHistory(long prior)
    {
        var id = Guid.NewGuid();
        var snapshot = new CountSubmission(1,Guid.NewGuid(),2,5,"opaque","rev",false,
            DateTimeOffset.UtcNow,[new(1,"42.7501")],[new(id,2,null,"Soap",null,1,2,null,"0")]);
        var writes = CountWrites.Plan(snapshot,prior);
        Assert.Equal(prior == 0 ? new CountFields(42.7501m,null,42.7501m)
            : new CountFields(null,42.7501m,42.7501m), writes.Existing[1]);
        Assert.Equal(prior == 0 ? new CountFields(0m,null,0m)
            : new CountFields(null,0m,0m), writes.Added[id]);
        Assert.Throws<ArgumentOutOfRangeException>(() => CountWrites.Plan(snapshot,-1));
    }

    [Fact]
    public void ValidateCurrentSnapshotWithoutChoosingAStage()
    {
        var line = new BlindLine(1,null,"Soap","Blue","Box","Good",null,2,3,"0003");
        var current = new BlindSheet(new(5,2,"North","001","Test",null,null,1),[line],
            [line],[new(2,"Box"),new(4,"Each")],[new(3,"Good")]);
        var window = new CountWindow("rev",true);
        var submission = new CountSubmission(1,Guid.NewGuid(),2,5,"rev","rev",false,
            DateTimeOffset.UtcNow,[new(1,"0")],[]);
        string? Check(CountSubmission data) => CountValidation.Validate(current,window,data,20);
        Assert.Null(Check(submission));
        Assert.Equal("count-conflict",Check(submission with { Revision="stale" }));
        Assert.Equal("count-conflict",Check(submission with { StageId="changed" }));
        Assert.Equal("invalid-count-line",Check(submission with { Values=[new(1,"")] }));
        Assert.Equal("invalid-count-line",Check(submission with { Values=[new(1,"0"),new(1,"0")] }));
        Assert.Equal("invalid-count-line",Check(submission with { Values=[new(1,"1.23456")] }));
        var extra = new NewCountValue(Guid.NewGuid(),1,"0003","Soap","Blue",2,3,null,"42.25");
        Assert.Equal("duplicate-count-line",Check(submission with { Additions=[extra] }));
        Assert.Null(Check(submission with { Additions=[extra with { UnitId=4 }] }));
        Assert.Equal("count-incomplete",Check(submission with { Values=[],Additions=[extra] }));
        Assert.Equal("invalid-addition",Check(submission with { Additions=[extra with { UnitId=33 }] }));
    }

    [Fact]
    public void SnapshotCodeMatchesTheEntirePreparedIdentity()
    {
        var line = new BlindLine(1,"NOT-A-BARCODE","Soap","Blue","Box","Good","2028-01-01",2,3);
        var inventory = line with { Id=9, Code="000042" };
        var mapped = ManagerInventoryReader.MapCodes([line,line with { UnitId=33 }],
            [inventory,inventory with { Id=11, Code="0043" },inventory with { Description="Red",Code="other" },
             inventory with { ConditionId=4,Code="wrong" },inventory with { Expiry=null,Code="unknown" }]);
        Assert.Null(mapped[0].Code);
        Assert.Equal(new[]{"000042","0043"},mapped[0].Codes);
        Assert.Empty(mapped[1].Codes!);
        Assert.Equal("000042",ManagerInventoryReader.MapCodes([line],[inventory]).Single().Code);
    }
}
