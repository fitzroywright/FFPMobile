using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text;
using Common.Security.Abstractions;
using Common.Security.Integration;
using Common.Security.Models;
using Common.Security.Services;
using FFPMobile.Api;
using FFPMobile.FfpManagerBridge;
using FFPMobile.Shared.WarehouseProtocol;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.DependencyInjection;
using Xunit;

namespace FFPMobile.Tests;

public sealed class WarehouseTests
{
    private static readonly Uri Origin = new("https://localhost/");
    private const string Password = "fixture-password";

    [Fact]
    public async Task Registration_Requires_Approval_And_Admin_Uses_Approved_Identity()
    {
        await using var host = await Host.StartAsync();
        using var tablet = new Tablet(host.Http);
        var first = await tablet.Api.RegisterAsync(Origin, "Warehouse Tablet");
        var repeated = await tablet.Api.RegisterAsync(Origin, "Another name");
        Assert.Equal(first, repeated);
        Assert.Equal(DeviceStatus.PendingApproval, first.Status);
        Assert.Null(first.LastSuccessfulConnectionUtc);
        await Fails("device-pending", () => tablet.Api.LoginAsync(Origin, "alice", Password));
        Assert.Equal(HttpStatusCode.Forbidden, await host.StatusAsync(first.Id, "Approved", "alice"));
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(first.Id, "Approved"));
        var session = await tablet.Api.LoginAsync(Origin, "alice", Password);
        Assert.Equal("Alice", session.DisplayName);
        Assert.NotNull((await tablet.Api.StatusAsync(Origin)).LastSuccessfulConnectionUtc);
    }

    [Theory]
    [InlineData("alice", "incorrect", "employee-not-authorized")]
    [InlineData("disabled-in-ad", Password, "employee-not-authorized")]
    [InlineData("disabled-in-common", Password, "employee-not-authorized")]
    [InlineData("unbound", Password, "employee-not-authorized")]
    [InlineData("no-warehouse", Password, "warehouse-access-denied")]
    public async Task Unauthorized_Employees_Are_Denied(string login, string password, string code)
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        await Fails(code, () => tablet.Api.LoginAsync(Origin, login, password));
        Assert.Null(host.Accounts.Find("unbound"));
    }

    [Fact]
    public async Task A_Device_Administrator_Needs_Explicit_Warehouse_Enrollment_And_Erp_Permissions()
    {
        await using var defaultHost = await Host.StartAsync();
        using var defaultTablet = await defaultHost.ApproveAsync();
        await Fails("employee-not-authorized", () => defaultTablet.Api.LoginAsync(Origin, "admin", Password));

        await using var approvedHost = await Host.StartAsync(allowAdministratorAsEmployee: true);
        using var tablet = await approvedHost.ApproveAsync();
        approvedHost.Permissions.Modules = [];
        await Fails("warehouse-access-denied", () => tablet.Api.LoginAsync(Origin, "admin", Password));
        approvedHost.Permissions.Modules = [WarehouseModules.StockCounts];
        var session = await tablet.Api.LoginAsync(Origin, "admin", Password);
        Assert.Equal([WarehouseModules.StockCounts], session.AuthorizedModules);
    }

    [Theory]
    [InlineData(Protocol.FieldOfficers)]
    [InlineData(Protocol.SecurityPost)]
    public async Task Other_Applications_Require_Their_Own_Approval_And_Permission_Source(string application)
    {
        await using var host = await Host.StartAsync(allowAdministratorAsEmployee: true);
        using var tablet = new Tablet(host.Http, application);
        var registered = await tablet.Api.RegisterAsync(Origin, "Operations tablet");
        Assert.Equal(application, registered.Application);
        await Fails("device-pending", () => tablet.Api.LoginAsync(Origin, "alice", Password));

        var warehouse = new WarehouseApiClient(host.Http, tablet);
        await Fails("application-mismatch", () => warehouse.RegisterAsync(Origin, "Wrong application"));
        await Fails("application-mismatch", () => warehouse.LoginAsync(Origin, "alice", Password));
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(registered.Id, "Approved"));
        await Fails("employee-not-authorized", () => tablet.Api.LoginAsync(Origin, "admin", Password));
        await Fails("application-permissions-unavailable", () => tablet.Api.LoginAsync(Origin, "alice", Password));
        Assert.Equal(application, (await tablet.Api.StatusAsync(Origin)).Application);
    }

    [Theory]
    [InlineData(Protocol.FieldOfficers, "purchase-orders")]
    [InlineData(Protocol.SecurityPost, "dispatch-verification")]
    public async Task An_Application_Uses_Only_Its_Own_Permission_Source(string application, string module)
    {
        await using var host = await Host.StartAsync(application: application, applicationModule: module);
        using var tablet = new Tablet(host.Http, application);
        var registered = await tablet.Api.RegisterAsync(Origin, "Operations tablet");
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(registered.Id, "Approved"));
        var session = await tablet.Api.LoginAsync(Origin, "alice", Password);
        Assert.Equal([module], session.AuthorizedModules);
        Assert.Equal([module], (await tablet.Api.ValidateAsync(Origin, session.AccessToken, false)).AuthorizedModules);
    }

    [Fact]
    public async Task A_Security_Post_Administrator_Enrollment_Does_Not_Apply_To_Field_Officers()
    {
        await using var host = await Host.StartAsync(additionalAdministratorApplication: Protocol.SecurityPost);
        using var security = await host.ApproveAsync(Protocol.SecurityPost);
        await Fails("application-permissions-unavailable", () => security.Api.LoginAsync(Origin, "admin", Password));

        using var field = await host.ApproveAsync(Protocol.FieldOfficers);
        await Fails("employee-not-authorized", () => field.Api.LoginAsync(Origin, "admin", Password));
    }

    [Theory]
    [InlineData(WarehouseModules.StockCounts)]
    [InlineData(WarehouseModules.InventoryReports)]
    [InlineData(WarehouseModules.DeliveryOrders)]
    [InlineData(WarehouseModules.ReturnToStock)]
    [InlineData(WarehouseModules.GoodsReceival)]
    public async Task Permission_Decisions_Are_Module_Specific_And_Rechecked(string module)
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        host.Permissions.Modules = [module];
        var session = await tablet.Api.LoginAsync(Origin, "alice", Password);
        Assert.Equal([module], session.AuthorizedModules);
        using var request = tablet.SignedGet("/api/auth/permissions", session.AccessToken);
        using var response = await host.Http.SendAsync(request);
        var current = await response.Content.ReadFromJsonAsync<ModuleResponse>();
        Assert.Equal([module], current!.AuthorizedModules);
        host.Permissions.Modules = [];
        await Fails("warehouse-access-denied", () => tablet.Api.ValidateAsync(Origin, session.AccessToken, false));
    }

    [Fact]
    public async Task Suspension_And_Revocation_Invalidate_Sessions_And_Revocation_Is_Terminal()
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        var session = await tablet.Api.LoginAsync(Origin, "alice", Password);
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(tablet.Id, "Suspended"));
        await Fails("device-suspended", () => tablet.Api.ValidateAsync(Origin, session.AccessToken, false));
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(tablet.Id, "Approved"));
        await Fails("session-expired", () => tablet.Api.ValidateAsync(Origin, session.AccessToken, false));
        Assert.Equal(HttpStatusCode.NoContent, await host.StatusAsync(tablet.Id, "Revoked"));
        await Fails("device-revoked", () => tablet.Api.LoginAsync(Origin, "alice", Password));
        Assert.Equal(HttpStatusCode.Conflict, await host.StatusAsync(tablet.Id, "Approved"));
    }

    [Fact]
    public async Task Refresh_Logout_Account_Revocation_And_Expiry_Invalidate_Tokens()
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        var api = tablet.Api;
        var initial = await api.LoginAsync(Origin, "alice", Password);
        var refreshed = await api.ValidateAsync(Origin, initial.AccessToken, true);
        Assert.NotEqual(initial.AccessToken, refreshed.AccessToken);
        await Fails("session-expired", () => api.ValidateAsync(Origin, initial.AccessToken, false));
        await api.LogoutAsync(Origin, refreshed.AccessToken);
        await Fails("session-expired", () => api.ValidateAsync(Origin, refreshed.AccessToken, false));
        var revoked = await api.LoginAsync(Origin, "alice", Password);
        host.Accounts.RevokeSessions("alice", "test");
        await Fails("session-expired", () => api.ValidateAsync(Origin, revoked.AccessToken, false));
        var expires = await api.LoginAsync(Origin, "alice", Password);
        host.Clock.Offset = TimeSpan.FromMinutes(31);
        Assert.Null(host.Sessions.Find(expires.AccessToken, host.Devices.Find(tablet.Id)!));
    }

    [Fact]
    public async Task Shared_Tablet_Separates_Employees_And_Tokens_Cannot_Move_Between_Installations()
    {
        await using var host = await Host.StartAsync();
        using var shared = await host.ApproveAsync();
        using var another = await host.ApproveAsync();
        var alice = await shared.Api.LoginAsync(Origin, "alice", Password);
        await Fails("session-expired", () => another.Api.ValidateAsync(Origin, alice.AccessToken, false));
        var beth = await shared.Api.LoginAsync(Origin, "beth", Password);
        Assert.Equal("Beth", beth.DisplayName);
        await shared.Api.LogoutAsync(Origin, alice.AccessToken);
        Assert.Equal("Beth", (await shared.Api.ValidateAsync(Origin, beth.AccessToken, false)).DisplayName);
        await Fails("session-expired", () => shared.Api.ValidateAsync(Origin, alice.AccessToken, false));
        using var signed = shared.SignedGet("/api/auth/me", beth.AccessToken);
        using var replay = shared.SignedGet("/api/auth/me", beth.AccessToken, signed);
        Assert.Equal(HttpStatusCode.OK, (await host.Http.SendAsync(signed)).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, (await host.Http.SendAsync(replay)).StatusCode);
    }

    [Fact]
    public async Task Client_Rejects_Http_And_Reports_API_Connectivity_Failure()
    {
        using var http = new HttpClient(new FailureHandler());
        using var tablet = new Tablet(http);
        await Assert.ThrowsAsync<HttpRequestException>(() => tablet.Api.StatusAsync(Origin));
        await Assert.ThrowsAsync<ArgumentException>(() => tablet.Api.LoginAsync(new Uri("http://localhost"), "alice", Password));
    }

    private static async Task Fails(string code, Func<Task> request) =>
        Assert.Equal(code, (await Assert.ThrowsAsync<MobileApiException>(request)).Code);

    private sealed record ModuleResponse(string[] AuthorizedModules);

    private sealed class FailureHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromException<HttpResponseMessage>(new HttpRequestException("Test API is unreachable"));
    }

    private sealed class Tablet : IDisposable, IInstallationKey
    {
        private readonly ECDsa key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        public Tablet(HttpClient http, string application = Protocol.Application) =>
            Api = new WarehouseApiClient(http, this, application);
        public WarehouseApiClient Api { get; }
        public byte[] PublicKey => key.ExportSubjectPublicKeyInfo();
        public string Id => Protocol.InstallationId(PublicKey);
        public byte[] Sign(byte[] data) =>
            key.SignData(data, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
        public void Dispose() => key.Dispose();

        public HttpRequestMessage SignedGet(string path, string token, HttpRequestMessage? original = null, string method="GET")
        {
            var request = new HttpRequestMessage(new HttpMethod(method), path);
            request.Headers.Authorization = new("Bearer", token);
            string nonce = Guid.NewGuid().ToString("N");
            string time = DateTimeOffset.UtcNow.ToUnixTimeSeconds().ToString();
            if (original is not null)
            {
                foreach (var name in new[] { Protocol.InstallationHeader, Protocol.NonceHeader, Protocol.TimeHeader, Protocol.SignatureHeader })
                    request.Headers.Add(name, original.Headers.GetValues(name));
                return request;
            }
            request.Headers.Add(Protocol.InstallationHeader, Id);
            request.Headers.Add(Protocol.NonceHeader, nonce);
            request.Headers.Add(Protocol.TimeHeader, time);
            request.Headers.Add(Protocol.SignatureHeader,
                Convert.ToBase64String(Sign(Protocol.SigningInput(method, path, Id, nonce, time, token))));
            return request;
        }
    }

    private sealed class Clock : TimeProvider
    {
        public TimeSpan Offset { get; set; }
        public override DateTimeOffset GetUtcNow() => DateTimeOffset.UtcNow + Offset;
    }

    [Fact]
    public async Task Employee_enrollment_requires_AD_employee_and_XAF_and_pins_identity()
    {
        var connection=$"Data Source={Guid.NewGuid():N};Mode=Memory;Cache=Shared;Pooling=False";
        using var keeper=new SqliteConnection(connection);
        keeper.Open();
        var store=new RelationalAccountStore(()=>new SqliteConnection(connection),"ffp-mobile");
        store.EnsureSchema();
        var ad=new Directory();
        var domain=Guid.Parse(ad.Identity("staff").Key.ScopeId);
        var manager=Guid.NewGuid();
        var allow=false;
        var permissions=new XafWarehouseAccess(new Dictionary<string,FfpManagerBinding> {
            ["admin"]=new(domain,Guid.NewGuid(),Guid.NewGuid())
        },(id,_)=>Task.FromResult<EffectiveWarehousePermissions?>(allow ?
            new(id,[WarehouseModules.StockCounts]) : null));
        var enrollment=new StaffEnrollment(connection,"FFP",new HashSet<string>(),
            (name,_)=>Task.FromResult<Guid?>(name=="staff" ? manager : null));
        var authentication=new EmployeeAuthentication(ad,store,enrollment);
        Task<BoundEmployee?> Login(string name="staff",string password=Password) =>
            authentication.StaffAsync(name,password,new HashSet<string>(),permissions,default);
        Assert.Null(await Login());
        allow=true;
        Assert.Null(await Login("unknown"));
        Assert.Null(await Login("staff","bad"));
        Assert.Null(await Login("disabled-in-ad"));
        Assert.Empty(store.List());
        var staff=Assert.IsType<BoundEmployee>(await Login());
        Assert.Equal(AccountPopulation.Staff,staff.Account.Population);
        Assert.Equal(manager,await permissions.VerifiedUserAsync(staff.Identity,default));
        Assert.Null(authentication.Authenticate("staff",Password,AccountPopulation.Administrator));
        Assert.Equal(staff.Account.Id,(await Login())?.Account.Id);
        Assert.Single(store.List());
        allow=false;
        Assert.Null(await Login());
        Assert.Empty(await permissions.ResolveAsync(staff.Identity,default));
        allow=true;
        var original=manager;
        manager=Guid.NewGuid();
        Assert.Null(await Login());
        manager=original;
        store.SetStatus(staff.Account.Id,SecurityAccountStatus.Suspended,"test");
        Assert.Null(await Login());
        Assert.Equal(SecurityAccountStatus.Suspended,store.Find(staff.Account.Id)?.Status);
    }

    private sealed class Directory : IAuthenticator
    {
        private readonly Dictionary<string, VerifiedIdentity> identities = new();
        private readonly Guid domain = Guid.NewGuid();
        public VerifiedIdentity Identity(string name) => identities.TryGetValue(name, out var identity) ? identity :
            identities[name] = new(new("active-directory", domain.ToString(), Guid.NewGuid().ToString()),
                AuthenticationProviderKind.ActiveDirectory, name, name, DateTimeOffset.UtcNow, "test");

        public AuthenticationResult Authenticate(string loginName, string password) =>
            password != Password ? AuthenticationResult.Failed() :
            loginName == "disabled-in-ad" ? AuthenticationResult.Failed(AuthenticationFailure.Disabled) :
            AuthenticationResult.Succeeded(Identity(loginName), new());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Inventory_rejects_revoked_device_or_expired_session(bool revoke)
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        host.Permissions.Modules = [WarehouseModules.InventoryReports];
        var session = await tablet.Api.LoginAsync(Origin,"alice",Password);
        if (revoke) Assert.Equal(HttpStatusCode.NoContent,await host.StatusAsync(tablet.Id,"Revoked"));
        else host.Clock.Offset = TimeSpan.FromMinutes(31);
        using var request = tablet.SignedGet("/api/warehouses/1/inventory",session.AccessToken);
        var response = await host.Http.SendAsync(request);
        Assert.Equal(revoke ? HttpStatusCode.Forbidden : HttpStatusCode.Unauthorized, response.StatusCode);
    }

    private sealed class FixtureInventory : IInventoryReader, ICountSheetReader
    {
        private static readonly CountHeader Sheet = new(7,1,"North","007","Cycle",null,null,1);
        public Task<IReadOnlyList<CountHeader>> ListSheetsAsync(IReadOnlyList<long> ids,CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<CountHeader>>(ids.Contains(1) ? [Sheet] : []);
        public Task<BlindSheet?> OpenSheetAsync(long warehouse,long sheet,CancellationToken ct) =>
            Task.FromResult<BlindSheet?>(warehouse == 1 && sheet == 7 ? new BlindSheet(Sheet,
                [new(8,"0007","Soap",null,"Box","Good",null)]) : null);
        public bool Fail { get; set; }
        public Task<bool> ReadyAsync(CancellationToken ct) => Task.FromResult(!Fail);
        public Task<IReadOnlyList<WarehouseOption>> WarehousesAsync(IReadOnlyList<long> ids, CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<WarehouseOption>>(ids.Select(id => new WarehouseOption(id,"A","Store")).ToArray());

        public Task<InventoryPage> ReadAsync(InventoryQuery query, CancellationToken ct)
        {
            if (Fail) throw new TimeoutException();
            InventoryRow[] rows = [
                new(12,"A","Soap","Each","Good",new(2030,1,1),3.25m,null,2m,1,4,"C1","S1",DateReceived:new(2026,1,31,23,59,59),Category:"Supplies",SubCategory:"Hygiene"),
                new(13,"B","Soap","Box","Damaged",null,1m,0,1m,1,5,"C2","S2",Category:"Supplies",SubCategory:"Cleaning")
            ];
            var selected = rows.Where(row => (query.Item == null || row.Id == query.Item) &&
                (query.Category == null || query.Category == row.Category) &&
                (query.SubCategory == null || query.SubCategory == row.SubCategory) &&
                (query.ReceivedFrom == null || row.DateReceived >= query.ReceivedFrom.Value.ToDateTime(TimeOnly.MinValue)) &&
                (query.ReceivedThrough == null || row.DateReceived < query.ReceivedThrough.Value.AddDays(1).ToDateTime(TimeOnly.MinValue)) &&
                (query.ContainerNo == null || query.ContainerNo == row.Container) &&
                (query.Unit == null || query.Unit == row.Unit) &&
                (query.Search == null || row.Name.Contains(query.Search)) &&
                (query.Condition == null || query.Condition == row.Condition) &&
                (query.From == null || row.Expiry >= query.From.Value.ToDateTime(TimeOnly.MinValue))).ToList();
            return Task.FromResult(new InventoryPage(query.Warehouse,DateTimeOffset.UtcNow,query.Page,
                query.Size,selected.Count,selected.Skip((query.Page-1)*query.Size).Take(query.Size).ToArray()));
        }
    }

    [Fact]
    public async Task Signed_inventory_rechecks_warehouse_and_module_and_handles_failure()
    {
        await using var host = await Host.StartAsync();
        using var tablet = await host.ApproveAsync();
        host.Permissions.Modules = [WarehouseModules.InventoryReports];
        var session = await tablet.Api.LoginAsync(Origin,"alice",Password);
        async Task<HttpResponseMessage> Get(string path, string query = "")
        {
            using var request = tablet.SignedGet("/api/warehouses"+path,session.AccessToken);
            request.RequestUri = new Uri(Origin,"/api/warehouses"+path+query);
            return await host.Http.SendAsync(request);
        }
        Assert.Equal(HttpStatusCode.Unauthorized,(await host.Http.GetAsync("/api/warehouses")).StatusCode);
        Assert.Equal(1,Assert.Single((await (await Get("")).Content.ReadFromJsonAsync<WarehouseOption[]>())!).Id);
        Assert.Equal(HttpStatusCode.Forbidden,(await Get("/2/inventory")).StatusCode);
        Assert.Equal(HttpStatusCode.Forbidden,(await Get("/2/inventory/12/containers")).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest,(await Get("/1/inventory","?size=101")).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest,(await Get("/1/inventory","?sort=invalid")).StatusCode);
        async Task<InventoryPage> Page(string path,string query = "") =>
            (await (await Get("/1/inventory"+path,query)).EnsureSuccessStatusCode().Content.ReadFromJsonAsync<InventoryPage>())!;
        Assert.False((await Page("","?search=")).DemoData);
        Assert.Equal(2,(await Page("","?search=")).Total);
        Assert.Equal(2,(await Page("","?search=%20%20&records=true")).Total);
        var second = await Page("","?page=2&size=1");
        Assert.Equal(2,second.Total);
        Assert.Equal("Box",Assert.Single(second.Rows).Unit);
        const string day = "?receivedFrom=2026-01-31&receivedThrough=2026-01-31";
        Assert.Equal("C1", Assert.Single((await Page("",day)).Rows).Container);
        Assert.Equal("C1", Assert.Single((await Page("/12/containers",day)).Rows).Container);
        Assert.Empty((await Page("","?receivedFrom=2026-02-01")).Rows);
        Assert.Empty((await Page("","?receivedThrough=2026-01-30")).Rows);
        Assert.Equal(HttpStatusCode.BadRequest,(await Get("/1/inventory","?receivedFrom=2026-02-01&receivedThrough=2026-01-31")).StatusCode);
        var filtered = Assert.Single((await Page("","?category=Supplies&subCategory=Cleaning")).Rows);
        Assert.Equal("Supplies",filtered.Category);
        Assert.Equal("Cleaning",filtered.SubCategory);
        Assert.Empty((await Page("","?category=Other")).Rows);
        Assert.Equal("C2", Assert.Single((await Page("","?containerNo=C2")).Rows).Container);
        Assert.Empty((await Page("","?containerNo=C")).Rows);
        var first = Assert.Single((await Page("","?search=Soap&unit=Each&condition=Good&from=2029-01-01")).Rows);
        Assert.Equal(3.25m,first.OnHand);
        Assert.Null(first.OnOrder);
        Assert.Empty((await Page("","?search=Missing")).Rows);
        Assert.Equal(12,Assert.Single((await Page("/12")).Rows).Id);
        var line = Assert.Single((await Page("/12/containers")).Rows);
        Assert.Equal("C1",line.Container);
        Assert.Equal("S1",line.Serial);
        host.Inventory.Fail = true;
        Assert.Equal(HttpStatusCode.ServiceUnavailable,(await Get("/1/inventory")).StatusCode);
        host.Permissions.Modules = [WarehouseModules.StockCounts];
        Assert.Equal(HttpStatusCode.Forbidden,(await Get("/1/inventory")).StatusCode);
    }

    [Fact]
    public async Task Blind_counts_are_scoped_and_do_not_expose_balances()
    {
        await using var host = await Host.StartAsync(demoData:true);
        using var tablet = await host.ApproveAsync();
        var session = await tablet.Api.LoginAsync(Origin,"alice",Password);
        async Task<HttpResponseMessage> Get(string path)
        {
            using var request = tablet.SignedGet("/api/warehouses/"+path,session.AccessToken);
            return await host.Http.SendAsync(request);
        }
        Assert.Equal(HttpStatusCode.Unauthorized,(await host.Http.GetAsync("/api/warehouses/stock-counts")).StatusCode);
        Assert.Single((await (await Get("stock-counts")).Content.ReadFromJsonAsync<CountHeader[]>())!);
        Assert.Equal(HttpStatusCode.Forbidden,(await Get("2/stock-counts/7")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound,(await Get("1/stock-counts/99")).StatusCode);
        var body = await (await Get("1/stock-counts/7")).EnsureSuccessStatusCode().Content.ReadAsStringAsync();
        Assert.Contains("0007",body);
        Assert.Contains("\"demoData\":true",body);
        foreach(var key in new[]{"firstCount","secondCount","finalCount","onHand","unitCost"})
            Assert.DoesNotContain(key,body,StringComparison.OrdinalIgnoreCase);
        host.Permissions.Modules = [WarehouseModules.InventoryReports];
        Assert.Equal(HttpStatusCode.Forbidden,(await Get("stock-counts")).StatusCode);
    }

    private sealed class TestCountOperation : ICountProcessing, ICountReview
    {
        public CountState Review = new(1,7,"007",false,false,Guid.NewGuid(),1,null,null);
        public Task<List<CountState>> StatesAsync(IReadOnlyList<long> warehouses,long? sheet,bool demo,CancellationToken ct)
            => Task.FromResult<List<CountState>>(warehouses.Contains(1) ? [Review] : []);
        public Task ReturnAsync(CountActor actor,long warehouse,long sheet,Guid submission,string reason,bool demo,
            CancellationToken ct)
        {
            if (Review.Posted || Review.Locked || Review.SubmissionId!=submission) throw new CountConflict();
            Review=Review with { Reason=reason,ReturnedUtc=DateTimeOffset.UtcNow };
            return Task.CompletedTask;
        }
        public int Applied;
        public string Revision = "r1";
        private CountReceipt? receipt;
        public Task<CountWindow?> WindowAsync(CountActor actor,BlindSheet sheet,CancellationToken ct) =>
            Task.FromResult<CountWindow?>(new(Revision,false,Applied));
        public Task<CountReceipt?> ReceiptAsync(CountActor actor,long warehouse,long sheet,Guid id,CancellationToken ct) =>
            Task.FromResult(receipt?.SubmissionId == id ? receipt : null);
        public Task<CountReceipt> ProcessOnceAsync(CountActor actor,CountSubmission snapshot,CountWrites writes,CancellationToken ct)
        {
            Assert.NotEmpty(actor.Installation);
            Assert.NotEmpty(actor.Employee.AccountId);
            Assert.Equal((long)Applied,writes.ExpectedPriorSubmissions);
            Assert.Equal(new CountFields(0m,null,0m),writes.Existing[8]);
            Applied++;
            receipt = new(snapshot.SubmissionId,snapshot.WarehouseId,snapshot.SheetId,snapshot.StageId,
                snapshot.Revision,DateTimeOffset.UtcNow,[]) { Fingerprint=SqlCountProcessing.Hash(snapshot) };
            return Task.FromResult(receipt);
        }
    }

    [Fact]
    public async Task Signed_submission_revalidates_and_replays_receipt_before_checking_next_window()
    {
        var operation = new TestCountOperation();
        await using var host = await Host.StartAsync(processing:operation);
        using var tablet = await host.ApproveAsync();
        var session = await tablet.Api.LoginAsync(Origin,"alice",Password);
        const string path="/api/warehouses/1/stock-counts/7/submissions";
        var payload=new CountSubmission(1,Guid.NewGuid(),1,7,"r1","r1",false,
            DateTimeOffset.UtcNow,[new(8,"0")],[]);
        async Task<HttpResponseMessage> Send(CountSubmission data)
        {
            using var req=tablet.SignedGet(path,session.AccessToken,method:"POST");
            req.Content=new StringContent(System.Text.Json.JsonSerializer.Serialize(data),
                System.Text.Encoding.UTF8,"application/json");
            _=req.Content.Headers.ContentLength;
            return await host.Http.SendAsync(req);
        }
        Assert.Equal(HttpStatusCode.UnprocessableEntity,(await Send(payload with { Values=[new(8,"-1")] })).StatusCode);
        Assert.Equal(HttpStatusCode.OK,(await Send(payload)).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict,(await Send(payload with { Values=[new(8,"9")] })).StatusCode);
        operation.Revision="r2";
        Assert.Equal(HttpStatusCode.OK,(await Send(payload)).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict,(await Send(payload with { SubmissionId=Guid.NewGuid() })).StatusCode);
        Assert.Equal(1,operation.Applied);
        host.Permissions.Modules=[WarehouseModules.InventoryReports];
        Assert.Equal(HttpStatusCode.Forbidden,(await Send(payload)).StatusCode);
    }

    [Fact]
    public async Task Returning_requires_a_separate_grant_and_current_submission()
    {
        var operation=new TestCountOperation();
        await using var host=await Host.StartAsync(processing:operation);
        using var tablet=await host.ApproveAsync();
        var session=await tablet.Api.LoginAsync(Origin,"alice",Password);
        async Task<HttpStatusCode> Send(Guid id,string reason)
        {
            using var req=tablet.SignedGet($"/api/warehouses/1/stock-counts/7/submissions/{id}/return",
                session.AccessToken,method:"POST");
            req.Content=new StringContent(System.Text.Json.JsonSerializer.Serialize(new CountReturn(reason)),
                System.Text.Encoding.UTF8,"application/json");
            _=req.Content.Headers.ContentLength;
            using var response=await host.Http.SendAsync(req);
            return response.StatusCode;
        }
        var id=operation.Review.SubmissionId!.Value;
        Assert.Equal(HttpStatusCode.Forbidden,await Send(id,"Verify units"));
        host.Permissions.ReturnAllowed=true;
        Assert.Equal(HttpStatusCode.UnprocessableEntity,await Send(id," "));
        Assert.Equal(HttpStatusCode.Conflict,await Send(Guid.NewGuid(),"Verify units"));
        Assert.Equal(HttpStatusCode.NoContent,await Send(id,"Verify units"));
        using var request=tablet.SignedGet("/api/warehouses/stock-counts/status",session.AccessToken);
        using var result=await host.Http.SendAsync(request);
        Assert.Equal(HttpStatusCode.OK,result.StatusCode);
        Assert.Contains("Returned",await result.Content.ReadAsStringAsync());
        operation.Review=operation.Review with { Posted=true };
        Assert.Equal(HttpStatusCode.Conflict,await Send(id,"Verify units"));
    }

    private sealed class Permissions : IWarehousePermissionSource
    {
        public bool ReturnAllowed;
        public Task<IReadOnlyList<long>> CountReturnWarehousesAsync(WarehouseIdentity identity,CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<long>>(ReturnAllowed ? [1] : []);
        public Task<IReadOnlyList<long>> CountDraftWarehousesAsync(WarehouseIdentity identity,CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<long>>([1]);
        public Task<IReadOnlyList<long>> InventoryWarehousesAsync(WarehouseIdentity identity,CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<long>>([1]);
        public string[] Modules { get; set; } = [WarehouseModules.StockCounts];
        public Task<IReadOnlyList<string>> ResolveAsync(WarehouseIdentity employee, CancellationToken _) =>
            Task.FromResult<IReadOnlyList<string>>(employee.AccountId == "no-warehouse" ? [] : Modules);
        public Task<bool> IsReadyAsync(CancellationToken _) => Task.FromResult(true);
    }

    private sealed class Host(WebApplication app, SqliteConnection anchor) : IAsyncDisposable
    {
        public HttpClient Http { get; } = app.GetTestClient();
        public IAccountStore Accounts => app.Services.GetRequiredService<IAccountStore>();
        public DeviceStore Devices => app.Services.GetRequiredService<DeviceStore>();
        public Clock Clock => (Clock)app.Services.GetRequiredService<TimeProvider>();
        public MobileSessions Sessions => app.Services.GetRequiredService<MobileSessions>();
        public FixtureInventory Inventory => (FixtureInventory)app.Services.GetRequiredService<IInventoryReader>();
        public Permissions Permissions => (Permissions)app.Services.GetRequiredService<IWarehousePermissionSource>();

        public static async Task<Host> StartAsync(bool allowAdministratorAsEmployee = false,
            string? application = null, string? applicationModule = null, string? additionalAdministratorApplication = null, bool demoData = false, ICountProcessing? processing = null)
        {
            var builder = WebApplication.CreateBuilder();
            builder.WebHost.UseTestServer();
            builder.Configuration["FfpManager:DemoData"] = demoData.ToString();
            builder.Configuration["Devices:AdministratorAccountIds:0"] = "admin";
            if (allowAdministratorAsEmployee)
                builder.Configuration["Security:Warehouse:AdditionalAdministratorAccountIds:0"] = "admin";
            if (additionalAdministratorApplication is not null)
                builder.Configuration[$"Security:Applications:{additionalAdministratorApplication}:AdditionalAdministratorAccountIds:0"] = "admin";
            string connection = $"Data Source={Guid.NewGuid():N};Mode=Memory;Cache=Shared;Pooling=False";
            SqliteConnection anchor = new(connection);
            anchor.Open();
            builder.Services.AddCommonAccountStore(_ => new SqliteConnection(connection), "ffp-mobile");
            var directory = new Directory();
            builder.Services.AddSingleton<IAuthenticator>(directory);
            var clock = new Clock();
            builder.Services.AddSingleton<TimeProvider>(clock);
            builder.Services.AddSingleton(new DeviceStore(connection, clock));
            builder.Services.AddSingleton<EmployeeAuthentication>();
            builder.Services.AddSingleton<InstallationProof>();
            builder.Services.AddSingleton<OpaqueAccountSessions<DeviceSession>>();
            builder.Services.AddSingleton<MobileSessions>();
            builder.Services.AddSingleton<IWarehousePermissionSource, Permissions>();
            builder.Services.AddSingleton<IInventoryReader>(new FixtureInventory());
            if (processing != null) builder.Services.AddSingleton<ICountProcessing>(processing);
            if (application is not null && applicationModule is not null)
                builder.Services.AddKeyedSingleton<IWarehousePermissionSource>(application, new Permissions { Modules = [applicationModule] });
            var app = builder.Build();
            var accounts = app.Services.GetRequiredService<IAccountStore>();
            foreach (var (id, display, population, status) in new[]
            {
                ("alice", "Alice", AccountPopulation.Staff, SecurityAccountStatus.Active),
                ("beth", "Beth", AccountPopulation.Staff, SecurityAccountStatus.Active),
                ("no-warehouse", "No warehouse", AccountPopulation.Staff, SecurityAccountStatus.Active),
                ("disabled-in-common", "Disabled", AccountPopulation.Staff, SecurityAccountStatus.Disabled),
                ("admin", "Device Administrator", AccountPopulation.Administrator, SecurityAccountStatus.Active)
            })
                accounts.Create(new(id, id, display, AuthenticationProviderKind.ActiveDirectory, population, status,
                    directory.Identity(id).Key), "test");
            app.Services.GetRequiredService<DeviceStore>().Initialize();
            app.MapWarehouseEndpoints();
            await app.StartAsync();
            var host = new Host(app, anchor);
            host.Http.BaseAddress = Origin;
            return host;
        }

        public async Task<Tablet> ApproveAsync(string application = Protocol.Application)
        {
            var tablet = new Tablet(Http, application);
            await tablet.Api.RegisterAsync(Origin, "Test tablet");
            Assert.Equal(HttpStatusCode.NoContent, await StatusAsync(tablet.Id, "Approved"));
            return tablet;
        }

        public async Task<HttpStatusCode> StatusAsync(string id, string status, string actor = "admin")
        {
            using var request = new HttpRequestMessage(HttpMethod.Put, $"/api/admin/devices/{id}/status/{status}");
            request.Headers.Authorization = new AuthenticationHeaderValue("Basic",
                Convert.ToBase64String(Encoding.UTF8.GetBytes($"{actor}:{Password}")));
            using var response = await Http.SendAsync(request);
            return response.StatusCode;
        }

        public async ValueTask DisposeAsync()
        {
            Http.Dispose();
            await app.DisposeAsync();
            await anchor.DisposeAsync();
        }
    }
}
