using System.Net;
using System.Net.Http.Json;
using FFPMobile.FfpManagerBridge;
using Xunit;

namespace FFPMobile.Tests;

public sealed class BridgeTests
{
    [Theory]
    [InlineData("location")]
    [InlineData("bin")]
    public void StorageFiltersRespectManagerColumnLengths(string order)
    {
        var query = new InventoryQuery(1,null,false,Sort:order,Location:"Aisle 01",Bin:"0002");
        Assert.True(query.Valid);
        Assert.False((query with {Bin = new string('b',21)}).Valid);
        Assert.False((query with {Location = new string('l',21)}).Valid);
    }

    [Fact]
    public void SnapshotDoesNotGuessOneOfSeveralBins()
    {
        var line = new BlindLine(1,null,"Rice",null,"Bag",null,null);
        var source = line with { Code="003", Location="A", Bin="01" };
        var single = ManagerInventoryReader.MapCodes([line],[source]).Single();
        Assert.Equal("01",single.Bin);
        var many = ManagerInventoryReader.MapCodes([line],[source,source with { Bin="02" }]).Single();
        Assert.True(many.MultipleStoragePositions);
        Assert.Null(many.Bin);
        Assert.Equal("003",many.Code);
    }

    [Theory]
    [InlineData(1,"",true)]
    [InlineData(2,"",false)]
    [InlineData(2,"1",false)]
    [InlineData(2,"2",true)]
    [InlineData(2,"3",true)]
    [InlineData(2,"2,5",false)]
    [InlineData(2,"9999999999",false)]
    public void MandatoryCompatibilityFloor(long floor,string code,bool allowed) =>
        Assert.Equal(allowed,FFPMobile.Api.WarehouseEndpoints.MeetsWriteVersion(floor,code));

    private static readonly WarehouseIdentity Employee = new("common-id", Guid.NewGuid(), Guid.NewGuid());
    private static readonly Guid XafUser = Guid.NewGuid();

    [Theory]
    [InlineData("warehouse","inventory-reports")]
    [InlineData("field-officers","payment-requests")]
    [InlineData("security-post","visitor-log")]
    public async Task Test_admin_grants_are_application_specific_read_only_and_revocable(string resource,string module)
    {
        EffectiveWarehousePermissions? admin = new(XafUser,WarehouseModules.All.ToArray(),[3],[4],[4],[4],[4]);
        var source=XafWarehouseAccess.TestAccess(new Dictionary<string,FfpManagerBinding> {
            [Employee.AccountId]=new(Employee.DirectoryId,Employee.SubjectId,XafUser)
        }, (_,_)=>Task.FromResult<EffectiveWarehousePermissions?>(admin),resource);
        Assert.True(await source.IsReadyAsync(default));
        Assert.Contains(module,await source.ResolveAsync(Employee,default));
        Assert.Empty(await source.ResolveAsync(Employee with { SubjectId=Guid.NewGuid() },default));
        Assert.Empty(await source.CountSubmissionWarehousesAsync(Employee,default));
        Assert.Empty(await source.CountReturnWarehousesAsync(Employee,default));
        Assert.Empty(await source.CountAdditionWarehousesAsync(Employee,default));
        Assert.Equal(resource=="warehouse", (await source.InventoryWarehousesAsync(Employee,default)).Contains(3L));
        Assert.Equal(resource=="warehouse", (await source.CountDraftWarehousesAsync(Employee,default)).Contains(4L));
        var team=XafWarehouseAccess.TestAccess(new Dictionary<string,FfpManagerBinding> {
            [Employee.AccountId]=new(Employee.DirectoryId,Employee.SubjectId,XafUser)
        }, (_,_)=>Task.FromResult<EffectiveWarehousePermissions?>(admin),resource,true);
        Assert.Equal(resource=="warehouse",(await team.CountSubmissionWarehousesAsync(Employee,default)).Contains(4L));
        Assert.Empty(await team.CountReturnWarehousesAsync(Employee,default));
        admin=null;
        Assert.Empty(await team.CountSubmissionWarehousesAsync(Employee,default));
        Assert.False(await source.IsReadyAsync(default));
        Assert.Empty(await source.ResolveAsync(Employee,default));
        Assert.Null(await source.VerifiedUserAsync(Employee,default));
    }

    [Fact]
    public async Task Xaf_role_requires_bound_identity_and_is_rechecked_for_each_operation()
    {
        EffectiveWarehousePermissions? decision = new(XafUser,WarehouseModules.All.ToArray(),[3],[4]);
        int reads = 0;
        var source = new XafWarehouseAccess(new Dictionary<string,FfpManagerBinding> {
            [Employee.AccountId] = new(Employee.DirectoryId,Employee.SubjectId,XafUser)
        }, (id,ct) => { reads++; Assert.Equal(XafUser,id); return Task.FromResult<EffectiveWarehousePermissions?>(decision); });
        Assert.Empty(await source.ResolveAsync(Employee with { SubjectId = Guid.NewGuid() },default));
        Assert.Empty(await source.ResolveAsync(Employee with { DirectoryId = Guid.NewGuid() },default));
        Assert.Empty(await source.ResolveAsync(Employee with { AccountId = "other" },default));
        Assert.Equal(0,reads);
        Assert.Equal(6,(await source.ResolveAsync(Employee,default)).Count);
        Assert.Equal([3L],await source.InventoryWarehousesAsync(Employee,default));
        Assert.Equal([4L],await source.CountDraftWarehousesAsync(Employee,default));
        decision = decision with { UserId = Guid.NewGuid() };
        Assert.Empty(await source.ResolveAsync(Employee,default));
        decision = null;
        Assert.Empty(await source.ResolveAsync(Employee,default));
        Assert.Empty(await source.InventoryWarehousesAsync(Employee,default));
        Assert.Empty(await source.CountDraftWarehousesAsync(Employee,default));
        Assert.Equal(7,reads);
    }

    [Fact]
    public async Task Bridge_Sends_Verified_Identity_And_Only_Recognizes_Known_Modules()
    {
        using var transport = new Evaluator(XafUser, ["unrecognized", WarehouseModules.GoodsReceival, WarehouseModules.GoodsReceival]);
        using var http = new HttpClient(transport);
        var bridge = Create(http, XafUser);
        Assert.Equal([WarehouseModules.GoodsReceival], await bridge.ResolveAsync(Employee, default));
        Assert.Empty(await bridge.ResolveAsync(Employee with { SubjectId = Guid.NewGuid() }, default));
        Assert.Empty(await bridge.ResolveAsync(Employee with { AccountId = "missing" }, default));
        Assert.Equal(1, transport.Calls);
    }

    [Fact]
    public async Task Bridge_Rejects_A_Decision_For_A_Different_Xaf_User()
    {
        using var http = new HttpClient(new Evaluator(Guid.NewGuid(), [WarehouseModules.DeliveryOrders]));
        Assert.Empty(await Create(http, XafUser).ResolveAsync(Employee, default));
    }

    [Fact]
    public async Task Field_Officers_Bridge_Only_Accepts_Field_Officers_Modules()
    {
        using var http = new HttpClient(new Evaluator(XafUser,
            [WarehouseModules.StockCounts, "purchase-orders", "dispatch-verification"], "field-officers"));
        var bridge = new FfpManagerPermissionSource(http, new Uri("https://xaf.example/"),
            new Dictionary<string, FfpManagerBinding> { [Employee.AccountId] = new(Employee.DirectoryId, Employee.SubjectId, XafUser) },
            _ => Task.FromResult("test-service-token"), "field-officers", OtherMobileModules.FieldOfficers);
        Assert.Equal(["purchase-orders"], await bridge.ResolveAsync(Employee, default));
    }

    [Fact]
    public async Task Unconfigured_Bridge_Denies_Access_And_Readiness()
    {
        using var transport = new Evaluator(XafUser, [WarehouseModules.StockCounts]);
        using var http = new HttpClient(transport);
        var bridge = new FfpManagerPermissionSource(http, null, new Dictionary<string, FfpManagerBinding>(),
            _ => throw new InvalidOperationException());
        Assert.Empty(await bridge.ResolveAsync(Employee, default));
        Assert.False(await bridge.IsReadyAsync(default));
        Assert.Equal(0, transport.Calls);
    }

    private static FfpManagerPermissionSource Create(HttpClient http, Guid user) =>
        new(http, new Uri("https://xaf.example/"),
            new Dictionary<string, FfpManagerBinding> { [Employee.AccountId] = new(Employee.DirectoryId, Employee.SubjectId, user) },
            _ => Task.FromResult("test-service-token"));

    private sealed class Evaluator(Guid returnedUser, string[] modules, string resource = "warehouse") : HttpMessageHandler
    {
        public int Calls { get; private set; }
        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Calls++;
            Assert.Equal($"https://xaf.example/v1/{resource}/permissions", request.RequestUri!.AbsoluteUri);
            Assert.Equal("test-service-token", request.Headers.Authorization?.Parameter);
            var input = await request.Content!.ReadFromJsonAsync<DecisionRequest>(cancellationToken);
            Assert.Equal(new DecisionRequest(XafUser, Employee.DirectoryId, Employee.SubjectId), input);
            return new(HttpStatusCode.OK) { Content = JsonContent.Create(new EffectiveWarehousePermissions(returnedUser, modules)) };
        }
    }

    private sealed record DecisionRequest(Guid UserId, Guid DirectoryId, Guid SubjectId);
}
