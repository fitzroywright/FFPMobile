using FFPMobile.FfpManagerBridge;
using Xunit;

namespace FFPMobile.Tests;

public class TeamCountingTests
{
    [Fact]
    public void SidesAndAssignmentsHaveIndependentOfflineKeys()
    {
        var ids = new HashSet<long>();
        foreach(var assignment in new[] { 1,2,int.MaxValue })
            foreach(var side in new[] { true,false })
                Assert.True(ids.Add(SqlCountProcessing.WorkId(assignment,side)));
        Assert.Throws<CountConflict>(()=>SqlCountProcessing.WorkId(0,true));
    }

    [Fact]
    public void TeamAdditionsRequireAnAuthorizedCatalogueEntryAndDistinctIdentity()
    {
        var header=new CountHeader(SqlCountProcessing.WorkId(1,true),1,"Main","23","Stock",null,null,1,
            Team:new(3,1,"Annual","Pair","A","Main",null,"Leader",[]));
        var reference=new BlindLine(12,null,"Rice","Bag","lb","Good",null,2,3,"0012");
        var sheet=new BlindSheet(header,[reference with {Id=7}],[reference],
            [new(2,"lb"),new(4,"kg")],[new(3,"Good")],"rev","rev",true,true,true,new(),[]);
        var addition=new NewCountValue(Guid.NewGuid(),12,"0012","Rice","Bag",4,3,null,"1.2345");
        var data=new CountSubmission(1,Guid.NewGuid(),1,header.Id,"rev","rev",false,DateTimeOffset.UtcNow,
            [new(7,"0")],[addition]);
        Assert.Single(SqlCountProcessing.TeamValues(sheet,data,100));
        Assert.Throws<CountConflict>(()=>SqlCountProcessing.TeamValues(sheet with {CanAdd=false},data,100));
        foreach(var invalid in new[]{addition with {UnitId=2},addition with {ConditionId=42},
            addition with {Code="12"},addition with {ReferenceId=99},addition with {Quantity="-1"}})
            Assert.Throws<CountConflict>(()=>SqlCountProcessing.TeamValues(sheet,data with {Additions=[invalid]},100));
    }

    [Fact]
    public void RecountOnlyWritesRequestedLinesAndPreservesZero()
    {
        var header=new CountHeader(SqlCountProcessing.WorkId(1,false),1,"Main","23","Stock",null,null,2,
            Team:new(3,1,"Annual","Pair 1","B","Main","01","Leader",[]));
        var sheet=new BlindSheet(header,[new(7,null,"Rice",null,"bag",null,null),
            new(8,null,"Flour",null,"box",null,null)],Revision:"rev",CanSubmit:true,
            Previous:new() { [7]="42.125", [8]="15" },ReadOnlyLines:[7]);
        var data=new CountSubmission(1,Guid.NewGuid(),1,header.Id,"rev","rev",false,DateTimeOffset.UtcNow,
            [new(7,"42.1250"),new(8,"0")],[]);
        Assert.Equal(new CountValue(8,"0"), Assert.Single(SqlCountProcessing.TeamValues(sheet,data,100)));
        foreach(var bad in new[] {data with { Revision="old" },data with { StageId="old" },
            data with { Values=[new(7,"42"),new(8,"1")] },data with { Values=[new(8,"1")] },
            data with { SheetId=SqlCountProcessing.WorkId(1,true) }})
            Assert.Throws<CountConflict>(()=>SqlCountProcessing.TeamValues(sheet,bad,100));
        Assert.Throws<CountConflict>(()=>SqlCountProcessing.TeamValues(sheet with {CanSubmit=false},data,100));
    }
}