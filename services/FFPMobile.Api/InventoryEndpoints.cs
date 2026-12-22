using System.Diagnostics;
using FFPMobile.FfpManagerBridge;
using FFPMobile.Shared.WarehouseProtocol;

namespace FFPMobile.Api;

public static partial class WarehouseEndpoints
{
    private static async Task<bool> InventoryReady(WebApplication app, CancellationToken ct)
    {
        try { return await app.Services.GetRequiredService<IInventoryReader>().ReadyAsync(ct); }
        catch (Exception) when (!ct.IsCancellationRequested) { return false; }
    }

    private static bool DemoData(HttpContext http)
    {
        var config = http.RequestServices.GetRequiredService<IConfiguration>();
        // The wire flag partitions test submissions and drafts. Authentication stays unchanged.
        return config.GetValue<bool>("Kratos:Enabled")
            ? config["Kratos:Database"] == "FFP"
            : config.GetValue<bool>("FfpManager:DemoData");
    }

    // A compatibility check only. Signed device and user permissions are independently required.
    public static bool MeetsWriteVersion(long minimum, string version) =>
        minimum <= 1 || (long.TryParse(version, System.Globalization.NumberStyles.None,
            System.Globalization.CultureInfo.InvariantCulture,out var code) && code >= minimum && code <= 2100000000);

    private static void MapInventory(WebApplication app)
    {
        var group = app.MapGroup("/api/warehouses").RequireRateLimiting("sessions");
        group.AddEndpointFilter(async (ctx, next) =>
        {
            var http = ctx.HttpContext;
            var services = http.RequestServices;
            var log = services.GetRequiredService<ILoggerFactory>().CreateLogger("Warehouse.Inventory");
            var started = Stopwatch.GetTimestamp();
            string trace = http.TraceIdentifier;
            http.Response.Headers["X-Correlation-ID"] = trace;
            http.Response.Headers.CacheControl = "no-store";
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(http.RequestAborted);
            deadline.CancelAfter(TimeSpan.FromSeconds(17));
            var ct = deadline.Token;
            var phase = "authorization";
            try
            {
                var source = services.GetRequiredService<IWarehousePermissionSource>();
                var access = await AuthorizeAsync(http.Request, services.GetRequiredService<InstallationProof>(),
                    services.GetRequiredService<MobileSessions>(), services.GetRequiredService<DeviceStore>(), source, ct);
                if (access.Error != null)
                {
                    log.LogWarning("Inventory authentication or access denied {Trace} {Status}", trace,
                        (access.Error as IStatusCodeHttpResult)?.StatusCode);
                    return access.Error;
                }
                var counting = http.GetEndpoint()?.Metadata.GetMetadata<CountDraft>() != null;
                if (access.Device!.Details.Application != Protocol.Application ||
                    !access.Modules!.Contains(counting ? WarehouseModules.StockCounts : WarehouseModules.InventoryReports))
                    return Denied();
                if (HttpMethods.IsPost(http.Request.Method) &&
                    !MeetsWriteVersion(app.Configuration.GetValue<long>("Updates:WarehouseMinimumCode",1),
                        http.Request.Headers["X-Mobile-Version-Code"].ToString()))
                    return Error(StatusCodes.Status426UpgradeRequired,"update-required");
                var employee = access.Session!.Identity.Employee;
                var ids = counting ? await source.CountDraftWarehousesAsync(employee, ct)
                    : await source.InventoryWarehousesAsync(employee, ct);
                if (ids.Count == 0 || (http.Request.RouteValues.TryGetValue("warehouse", out var value) &&
                    (!long.TryParse(value?.ToString(), out long id) || !ids.Contains(id)))) return Denied();
                phase = "database";
                http.Items[typeof(InventoryQuery)] = new Scope(ids, services.GetRequiredService<IInventoryReader>(),ct,
                    new CountActor(employee,access.Device.Details.Id));
                return await next(ctx);
            }
            catch (OperationCanceledException) when (http.RequestAborted.IsCancellationRequested) { throw; }
            catch (CountDenied) { return Denied(); }
            catch (CountConflict) { return Error(409,"count-conflict"); }
            catch (Exception ex)
            {
                log.LogWarning("Inventory failure {Trace} {Phase} {Category}", trace,phase,ex.GetType().Name);
                return Error(503,"inventory-unavailable");
            }
            finally
            {
                log.LogInformation("Inventory response {Trace} {DurationMs}",trace,
                    Stopwatch.GetElapsedTime(started).TotalMilliseconds);
            }

            IResult Denied()
            {
                log.LogWarning("Inventory scope denied {Trace}",trace);
                return Error(403,"inventory-access-denied");
            }
        });
        MapCountProcessing(group,app.Configuration);
        group.MapGet("/stock-counts", async (HttpContext http) =>
        {
            var scope = Current(http);
            if (scope.Reader is not ICountSheetReader reader) return Error(503,"counts-unavailable");
            var rows = await reader.ListSheetsAsync(scope.Ids, scope.Token);
            if (http.RequestServices.GetService<ICountProcessing>() is SqlCountProcessing teams)
                rows=rows.Concat(await teams.Assignments(scope.Actor,scope.Ids,scope.Token)).ToArray();
            return Results.Ok(rows.Select(h => h with { DemoData = DemoData(http) }).ToArray());
        }).WithMetadata(new CountDraft()).Produces<CountHeader[]>();
        group.MapGet("/{warehouse:long}/stock-counts/{sheet:long}", async (HttpContext http,long warehouse,long sheet) =>
        {
            if (sheet <= 0) return Error(400,"invalid-sheet");
            var scope = Current(http);
            if (scope.Reader is not ICountSheetReader reader) return Error(503,"counts-unavailable");
            if(sheet>=SqlCountProcessing.TeamBase)
            {
                if(http.RequestServices.GetService<ICountProcessing>() is not SqlCountProcessing teams)
                    return Error(503,"count-processing-unavailable");
                var team=await teams.TeamSheet(scope.Actor,warehouse,sheet,scope.Token);
                return Results.Ok(team with { Header=team.Header with { DemoData=DemoData(http) } });
            }
            var result = await reader.OpenSheetAsync(warehouse,sheet,scope.Token);
            if (result == null) return Error(404,"sheet-unavailable");
            result = result with { Header = result.Header with { DemoData = DemoData(http) } };
            var source = http.RequestServices.GetRequiredService<IWarehousePermissionSource>();
            var canAdd = (await source.CountAdditionWarehousesAsync(scope.Actor.Employee,scope.Token)).Contains(warehouse);
            var processor = http.RequestServices.GetService<ICountProcessing>();
            var window = processor == null ? null : await processor.WindowAsync(scope.Actor,result,scope.Token);
            return Results.Ok(result with {
                Catalogue = canAdd ? result.Catalogue : null, Units = canAdd ? result.Units : null,
                Conditions = canAdd ? result.Conditions : null,
                CanAdd = canAdd && (window?.CanAdd ?? true), CanSubmit = window?.AcceptedSubmissions is >= 0, RequireComplete = true,
                // Keep pre-history drafts on their original partition until the first receipt.
                StageId = window?.AcceptedSubmissions is > 0 ? window.Revision : null,
                Revision = window?.Revision ?? result.Revision });
        }).WithMetadata(new CountDraft()).Produces<BlindSheet>();
        group.MapGet("", async (HttpContext http) =>
        {
            var scope = Current(http);
            var warehouses = await scope.Reader.WarehousesAsync(scope.Ids,scope.Token);
            return Results.Ok(warehouses.Select(w => w with { DemoData = DemoData(http) }).ToArray());
        }).Produces<WarehouseOption[]>();
        group.MapGet("/{warehouse:long}/inventory", (HttpContext http,long warehouse,
            int? page,int? size,string? search,string? unit,string? condition,DateOnly? from,DateOnly? through,
            string? sort,long? item,bool? records,string? containerNo,string? category,string? subCategory,
            DateOnly? receivedFrom,DateOnly? receivedThrough,string? location,string? bin) => Read(http,new(warehouse,item,false,page ?? 1,size ?? 30,
                string.IsNullOrWhiteSpace(search) ? null : search.Trim(),unit,condition,from,through,sort ?? "name",records ?? false,
                string.IsNullOrWhiteSpace(containerNo) ? null : containerNo.Trim(),
                string.IsNullOrWhiteSpace(category) ? null : category.Trim(),
                string.IsNullOrWhiteSpace(subCategory) ? null : subCategory.Trim(),receivedFrom,receivedThrough,location?.Trim(),bin?.Trim()))).Produces<InventoryPage>();
        group.MapGet("/{warehouse:long}/inventory/{item:long}", (HttpContext http,long warehouse,long item) =>
            Read(http,new(warehouse,item,false))).Produces<InventoryPage>();
        group.MapGet("/{warehouse:long}/inventory/{item:long}/containers",
            (HttpContext http,long warehouse,long item,int? page,int? size,string? containerNo,
                DateOnly? receivedFrom,DateOnly? receivedThrough,string? location,string? bin) =>
                Read(http,new(warehouse,item,true,page ?? 1,size ?? 30,
                    ContainerNo: string.IsNullOrWhiteSpace(containerNo) ? null : containerNo.Trim(),
                    ReceivedFrom: receivedFrom, ReceivedThrough: receivedThrough, Location: location?.Trim(), Bin: bin?.Trim()))).Produces<InventoryPage>();
    }

    private sealed record CountDraft;
    private record Scope(IReadOnlyList<long> Ids,IInventoryReader Reader,CancellationToken Token,CountActor Actor);
    private static Scope Current(HttpContext http) => (Scope)http.Items[typeof(InventoryQuery)]!;

    private static async Task<IResult> Read(HttpContext http, InventoryQuery query)
    {
        if (!query.Valid) return Error(400,"invalid-inventory-filter");
        var scope = Current(http);
        long start = Stopwatch.GetTimestamp();
        var page = await scope.Reader.ReadAsync(query,scope.Token);
        http.RequestServices.GetRequiredService<ILoggerFactory>().CreateLogger("Warehouse.Inventory")
            .LogInformation("Inventory query {Trace} {DurationMs}",http.TraceIdentifier,
                Stopwatch.GetElapsedTime(start).TotalMilliseconds);
        return query.Item.HasValue && page.Page == 1 && page.Rows.Count == 0
            ? Error(404,"inventory-not-found") : Results.Ok(page with { DemoData = DemoData(http) });
    }
}
