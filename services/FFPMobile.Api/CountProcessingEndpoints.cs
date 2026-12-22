using FFPMobile.FfpManagerBridge;
using Microsoft.AspNetCore.Http.Features;

namespace FFPMobile.Api;

public static partial class WarehouseEndpoints
{
    private static void MapCountProcessing(RouteGroupBuilder group,IConfiguration configuration)
    {
        const string path = "/{warehouse:long}/stock-counts/{sheet:long}/submissions";
        var maxLines = Math.Clamp(configuration.GetValue("StockCount:MaxLines",20000),1,50000);
        var maxBytes = Math.Clamp(configuration.GetValue("StockCount:MaxBytes",4194304),8192,8388608);
        group.MapGet("/stock-counts/status",async (HttpContext http) =>
        {
            var scope=Current(http);
            if (http.RequestServices.GetService<ICountProcessing>() is not ICountReview service)
                return Error(503,"count-processing-unavailable");
            var allowed=await http.RequestServices.GetRequiredService<IWarehousePermissionSource>()
                .CountReturnWarehousesAsync(scope.Actor.Employee,scope.Token);
            var states=await service.StatesAsync(scope.Ids,null,DemoData(http),scope.Token);
            return Results.Ok(states.Select(s=>s with { CanReturn=s.Status=="Submitted" && allowed.Contains(s.WarehouseId) }).ToArray());
        }).WithMetadata(new CountDraft()).Produces<CountState[]>();

        group.MapPost(path+"/{id:guid}/return",async (HttpContext http,long warehouse,long sheet,Guid id) =>
        {
            var scope=Current(http);
            if (http.RequestServices.GetService<ICountProcessing>() is not ICountReview service)
                return Error(503,"count-processing-unavailable");
            var permissions=http.RequestServices.GetRequiredService<IWarehousePermissionSource>();
            if (!(await permissions.CountReturnWarehousesAsync(scope.Actor.Employee,scope.Token)).Contains(warehouse))
                return Error(403,"return-denied");
            if (id==Guid.Empty || sheet<=0 || !http.Request.HasJsonContentType() ||
                http.Request.ContentLength is null or >8192) return Error(400,"invalid-return");
            CountReturn? input;
            try { input=await http.Request.ReadFromJsonAsync<CountReturn>(scope.Token); }
            catch (System.Text.Json.JsonException) { return Error(400,"invalid-return"); }
            if (input==null || string.IsNullOrWhiteSpace(input.Reason) || input.Reason.Length>400 ||
                input.Reason.Any(char.IsControl)) return Error(422,"return-reason-required");
            await service.ReturnAsync(scope.Actor,warehouse,sheet,id,input.Reason.Trim(),DemoData(http),scope.Token);
            return Results.NoContent();
        }).WithMetadata(new CountDraft()).Accepts<CountReturn>("application/json").Produces(204);

        group.MapGet(path+"/{id:guid}",async (HttpContext http,long warehouse,long sheet,Guid id) =>
        {
            var scope = Current(http);
            var service = http.RequestServices.GetService<ICountProcessing>();
            if (service == null) return Error(503,"count-processing-unavailable");
            var receipt = await service.ReceiptAsync(scope.Actor,warehouse,sheet,id,scope.Token);
            return receipt == null ? Error(404,"receipt-unavailable") : Results.Ok(receipt);
        }).WithMetadata(new CountDraft()).Produces<CountReceipt>();

        group.MapPost(path,async (HttpContext http,long warehouse,long sheet) =>
        {
            var scope = Current(http);
            var service = http.RequestServices.GetService<ICountProcessing>();
            if (service == null || scope.Reader is not ICountSheetReader reader)
                return Error(503,"count-processing-unavailable");
            var request = http.Request;
            if (!request.HasJsonContentType()) return Error(415,"json-required");
            if (request.ContentLength == null) return Error(411,"length-required");
            if (request.ContentLength>maxBytes) return Error(413,"count-too-large");
            if (http.Features.Get<IHttpMaxRequestBodySizeFeature>() is {IsReadOnly:false} feature)
                feature.MaxRequestBodySize=maxBytes;
            CountSubmission? data;
            try { data=await request.ReadFromJsonAsync<CountSubmission>(scope.Token); }
            catch (System.Text.Json.JsonException) { return Error(400,"invalid-count-payload"); }
            if (data==null || data.SheetId!=sheet || data.WarehouseId!=warehouse || data.Version!=1 ||
                data.SubmissionId==Guid.Empty || data.DemoData!=DemoData(http)) return Error(400,"invalid-count-payload");
            var prior = await service.ReceiptAsync(scope.Actor,warehouse,sheet,data.SubmissionId,scope.Token);
            if (prior!=null) return prior.Matches(data) ? Results.Ok(prior) : Error(409,"submission-id-reused");
            if(sheet>=SqlCountProcessing.TeamBase)
            {
                if(service is not SqlCountProcessing teams) return Error(503,"count-processing-unavailable");
                return Results.Ok(await teams.SubmitTeam(scope.Actor,data,maxLines,scope.Token));
            }
            var current = await reader.OpenSheetAsync(warehouse,sheet,scope.Token);
            if (current==null) return Error(409,"sheet-unavailable");
            current=current with { Header=current.Header with { DemoData=DemoData(http) } };
            var window=await service.WindowAsync(scope.Actor,current,scope.Token);
            if (window==null) return Error(403,"count-window-closed");
            if (data.Additions is {Length:>0} && !(await http.RequestServices.GetRequiredService<IWarehousePermissionSource>()
                .CountAdditionWarehousesAsync(scope.Actor.Employee,scope.Token)).Contains(warehouse))
                return Error(403,"addition-denied");
            var error=CountValidation.Validate(current,window,data,maxLines);
            if (error!=null) return Error(error switch {
                "count-conflict" or "duplicate-count-line"=>409,"addition-denied"=>403,_=>422
            },error);
            if (window.AcceptedSubmissions is not long accepted || accepted < 0)
                return Error(409,"count-history-unverified");
            return Results.Ok(await service.ProcessOnceAsync(scope.Actor,data,CountWrites.Plan(data,accepted),scope.Token));
        }).WithMetadata(new CountDraft()).Accepts<CountSubmission>("application/json").Produces<CountReceipt>();
    }
}
