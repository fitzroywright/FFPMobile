using System.Net.Http.Headers;
using System.Net.Http.Json;

namespace FFPMobile.FfpManagerBridge;

public sealed record WarehouseIdentity(string AccountId, Guid DirectoryId, Guid SubjectId)
{
    // Populated solely by the server after verified directory and employee lookup.
    [System.Text.Json.Serialization.JsonIgnore]
    public Guid? EmployeeUserId { get; init; }

    internal Guid? ManagerUser(IReadOnlyDictionary<string,FfpManagerBinding> bindings)
    {
        if (DirectoryId == Guid.Empty || SubjectId == Guid.Empty) return null;
        if (bindings.TryGetValue(AccountId, out var existing))
            return existing.DirectoryId == DirectoryId && existing.SubjectId == SubjectId &&
                existing.UserId != Guid.Empty ? existing.UserId : null;
        if (EmployeeUserId is not Guid id || id == Guid.Empty ||
            !bindings.Values.Any(b => b.DirectoryId == DirectoryId) ||
            bindings.Values.Any(b => b.UserId == id || b.SubjectId == SubjectId)) return null;
        return id;
    }
}
public sealed record EffectiveWarehousePermissions(Guid UserId, string[]? Modules, long[]? FullInventoryWarehouseIds = null,
    long[]? FullCountDraftWarehouseIds = null,long[]? CountAdditionWarehouseIds = null,long[]? CountSubmissionWarehouseIds = null,long[]? CountReturnWarehouseIds = null);
public sealed record FfpManagerBinding(Guid DirectoryId, Guid SubjectId, Guid UserId);

public static class WarehouseModules
{
    public const string StockCounts = "stock-counts";
    public const string InventoryReports = "inventory-reports";
    public const string DeliveryOrders = "delivery-orders";
    public const string ReturnToStock = "return-to-stock";
    public const string StockTransfers = "stock-transfers";
    public const string GoodsReceival = "goods-receival";

    public static IReadOnlyList<string> All { get; } = Array.AsReadOnly(
        new[] { StockCounts, InventoryReports, DeliveryOrders, ReturnToStock, GoodsReceival, StockTransfers });
}

public static class OtherMobileModules
{
    public static IReadOnlyList<string> FieldOfficers { get; } =
        Array.AsReadOnly(new[] { "purchase-orders", "payment-requests" });

    public static IReadOnlyList<string> SecurityPost { get; } =
        Array.AsReadOnly(new[] { "dispatch-verification", "vehicle-movements", "visitor-log" });
}

public interface IWarehousePermissionSource
{
    Task<Guid?> VerifiedUserAsync(WarehouseIdentity identity,CancellationToken ct) => Task.FromResult<Guid?>(null);
    Task<IReadOnlyList<string>> ResolveAsync(WarehouseIdentity identity, CancellationToken cancellationToken);
    Task<IReadOnlyList<long>> InventoryWarehousesAsync(WarehouseIdentity identity, CancellationToken ct) =>
        Task.FromResult<IReadOnlyList<long>>([]);
    Task<IReadOnlyList<long>> CountReturnWarehousesAsync(WarehouseIdentity identity,CancellationToken ct) =>
        Task.FromResult<IReadOnlyList<long>>([]);
    Task<IReadOnlyList<long>> CountSubmissionWarehousesAsync(WarehouseIdentity identity,CancellationToken ct) =>
        Task.FromResult<IReadOnlyList<long>>([]);
    Task<IReadOnlyList<long>> CountAdditionWarehousesAsync(WarehouseIdentity identity, CancellationToken ct) =>
        Task.FromResult<IReadOnlyList<long>>([]);
    Task<IReadOnlyList<long>> CountDraftWarehousesAsync(WarehouseIdentity identity, CancellationToken ct) =>
        Task.FromResult<IReadOnlyList<long>>([]);
    Task<bool> IsReadyAsync(CancellationToken cancellationToken);
}

// Only the ERP-side evaluator interprets XAF rules. This client accepts a decision for
// the explicitly bound XAF user and exposes stable capability IDs to mobile callers.
public sealed class FfpManagerPermissionSource(
    HttpClient client, Uri? origin, IReadOnlyDictionary<string, FfpManagerBinding> bindings,
    Func<CancellationToken, Task<string>> getServiceToken, string resource = "warehouse",
    IReadOnlyList<string>? supportedModules = null) : IWarehousePermissionSource
{
    public async Task<IReadOnlyList<string>> ResolveAsync(WarehouseIdentity identity, CancellationToken cancellationToken)
    {
        var decision = await DecisionAsync(identity, cancellationToken);
        return (supportedModules ?? WarehouseModules.All)
            .Where(module => decision?.Modules?.Contains(module, StringComparer.Ordinal) == true).ToArray();
    }

    public async Task<IReadOnlyList<long>> CountReturnWarehousesAsync(WarehouseIdentity identity,CancellationToken ct)
    {
        if (resource != "warehouse") return [];
        var decision = await DecisionAsync(identity,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.CountReturnWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountSubmissionWarehousesAsync(WarehouseIdentity identity,CancellationToken ct)
    {
        if (resource != "warehouse") return [];
        var decision = await DecisionAsync(identity,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.CountSubmissionWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountAdditionWarehousesAsync(WarehouseIdentity identity, CancellationToken ct)
    {
        if (resource != "warehouse") return [];
        var decision = await DecisionAsync(identity,ct);
        if (decision?.Modules?.Contains(WarehouseModules.StockCounts, StringComparer.Ordinal) != true) return [];
        return decision.CountAdditionWarehouseIds?.Where(x => x > 0).Distinct().ToArray() ?? [];
    }

    public async Task<IReadOnlyList<long>> CountDraftWarehousesAsync(WarehouseIdentity identity, CancellationToken ct)
    {
        if (resource != "warehouse") return [];
        var decision = await DecisionAsync(identity, ct);
        if (decision?.Modules?.Contains(WarehouseModules.StockCounts, StringComparer.Ordinal) != true) return [];
        return decision.FullCountDraftWarehouseIds?.Where(x => x > 0).Distinct().ToArray() ?? [];
    }

    public async Task<IReadOnlyList<long>> InventoryWarehousesAsync(WarehouseIdentity identity, CancellationToken ct)
    {
        if (resource != "warehouse") return [];
        var decision = await DecisionAsync(identity, ct);
        if (decision?.Modules?.Contains(WarehouseModules.InventoryReports, StringComparer.Ordinal) != true) return [];
        return decision.FullInventoryWarehouseIds?.Where(id => id > 0).Distinct().ToArray() ?? [];
    }

    public async Task<Guid?> VerifiedUserAsync(WarehouseIdentity identity,CancellationToken ct) =>
        (await DecisionAsync(identity,ct))?.UserId;

    private async Task<EffectiveWarehousePermissions?> DecisionAsync(WarehouseIdentity identity, CancellationToken cancellationToken)
    {
        if (origin is null || identity.ManagerUser(bindings) is not Guid userId) return null;
        using var request = await CreateRequestAsync(HttpMethod.Post, $"/v1/{resource}/permissions", cancellationToken);
        request.Content = JsonContent.Create(new { userId, identity.DirectoryId, identity.SubjectId });
        using var response = await client.SendAsync(request, cancellationToken);
        if (response.StatusCode is System.Net.HttpStatusCode.NotFound or System.Net.HttpStatusCode.Forbidden)
            return null;
        response.EnsureSuccessStatusCode();
        var decision = await response.Content.ReadFromJsonAsync<EffectiveWarehousePermissions>(cancellationToken);
        return decision?.UserId == userId ? decision : null;
    }

    public async Task<bool> IsReadyAsync(CancellationToken cancellationToken)
    {
        if (origin is null || bindings.Count == 0)
            return false;
        using var request = await CreateRequestAsync(HttpMethod.Get, $"/v1/{resource}/ready", cancellationToken);
        using var response = await client.SendAsync(request, cancellationToken);
        return response.IsSuccessStatusCode;
    }

    private async Task<HttpRequestMessage> CreateRequestAsync(HttpMethod method, string path, CancellationToken cancellationToken)
    {
        string token = await getServiceToken(cancellationToken);
        return new HttpRequestMessage(method, new Uri(origin!, path))
        {
            Headers = { Authorization = new AuthenticationHeaderValue("Bearer", token) }
        };
    }
}
