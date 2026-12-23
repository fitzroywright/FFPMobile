using System.Data;

namespace FFPMobile.FfpManagerBridge;

// Restricted roles require XAF's full criteria and member evaluation. Do not approximate
// them by adding individual SQL permission rows or looking at SQL Server privileges.
public sealed class XafWarehouseAccess(
    IReadOnlyDictionary<string,FfpManagerBinding> bindings,
    Func<Guid,CancellationToken,Task<EffectiveWarehousePermissions?>> evaluate,
    IReadOnlyList<string>? applicationModules = null) : IWarehousePermissionSource
{
    public static XafWarehouseAccess TestAccess(
        IReadOnlyDictionary<string,FfpManagerBinding> bindings,
        Func<Guid,CancellationToken,Task<EffectiveWarehousePermissions?>> evaluate,string resource,bool teams = false)
    {
        var modules = resource switch {
            "warehouse" => WarehouseModules.All,
            "field-officers" => OtherMobileModules.FieldOfficers,
            "security-post" => OtherMobileModules.SecurityPost,
            _ => throw new ArgumentOutOfRangeException(nameof(resource))
        };
        return new XafWarehouseAccess(bindings, async (id,ct) => {
            var admin = await evaluate(id,ct);
            if (admin is null || admin.UserId != id || admin.Modules is not { Length: > 0 }) return null;
            return resource == "warehouse"
                ? new EffectiveWarehousePermissions(id,admin.Modules,admin.FullInventoryWarehouseIds,admin.FullCountDraftWarehouseIds,
                    teams ? admin.CountAdditionWarehouseIds : null, teams ? admin.CountSubmissionWarehouseIds : null)
                : new EffectiveWarehousePermissions(id,modules.ToArray());
        },modules);
    }

    public async Task<Guid?> VerifiedUserAsync(WarehouseIdentity identity,CancellationToken ct) =>
        (await Decision(identity,ct))?.UserId;

    private async Task<EffectiveWarehousePermissions?> Decision(WarehouseIdentity employee,CancellationToken ct)
    {
        if (employee.ManagerUser(bindings) is not Guid id) return null;
        var result = await evaluate(id,ct);
        return result?.UserId == id ? result : null;
    }

    public async Task<IReadOnlyList<string>> ResolveAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return (applicationModules ?? WarehouseModules.All).Where(x => decision?.Modules?.Contains(x) == true).ToArray();
    }

    public async Task<IReadOnlyList<long>> InventoryWarehousesAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return decision?.Modules?.Contains(WarehouseModules.InventoryReports) == true
            ? decision.FullInventoryWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountReturnWarehousesAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.CountReturnWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountSubmissionWarehousesAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.CountSubmissionWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountAdditionWarehousesAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.CountAdditionWarehouseIds ?? [] : [];
    }

    public async Task<IReadOnlyList<long>> CountDraftWarehousesAsync(WarehouseIdentity employee,CancellationToken ct)
    {
        var decision = await Decision(employee,ct);
        return decision?.Modules?.Contains(WarehouseModules.StockCounts) == true
            ? decision.FullCountDraftWarehouseIds ?? [] : [];
    }

    public async Task<bool> IsReadyAsync(CancellationToken ct)
    {
        if (bindings.Count == 0) return false;
        var id = bindings.Values.First().UserId;
        return (await evaluate(id,ct))?.UserId == id;
    }
}

public sealed partial class ManagerInventoryReader
{
    public async Task<Guid?> EmployeeUserAsync(string login,CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(login) || login.Length>256) return null;
        await using var db=await OpenAsync(ct);
        using var cmd=db.CreateCommand();
        cmd.CommandTimeout=6;
        cmd.CommandText="""
            SELECT TOP (2) u.Oid,u.UserName,e.LoginName
            FROM dbo.PermissionPolicyUser u
            JOIN dbo.PermissionUsers p ON p.Oid=u.Oid
            JOIN dbo.Employees e ON e.LoginName=u.UserName
            WHERE u.UserName=@login AND u.IsActive=1 AND u.GCRecord IS NULL AND e.IsActive=1
            """;
        cmd.Parameters.Add("@login",SqlDbType.NVarChar,256).Value=login;
        await using var rows=await cmd.ExecuteReaderAsync(ct);
        if (!await rows.ReadAsync(ct) || !login.Equals(rows.GetString(1),StringComparison.OrdinalIgnoreCase) ||
            !login.Equals(rows.GetString(2),StringComparison.OrdinalIgnoreCase)) return null;
        var id=rows.GetGuid(0);
        return id==Guid.Empty || await rows.ReadAsync(ct) ? null : id;
    }

    public async Task<EffectiveWarehousePermissions?> ReadXafAdministratorAsync(Guid user,CancellationToken ct)
    {
        await using var db = await OpenAsync(ct);
        using var cmd = db.CreateCommand();
        cmd.CommandTimeout = 6;
        cmd.CommandText = """
            SELECT w.ID,w.ShowInWarehouseReports,w.IsActive
            FROM dbo.Warehouses w
            WHERE (w.ShowInWarehouseReports=1 OR w.IsActive=1)
              AND EXISTS (
                SELECT 1 FROM dbo.PermissionPolicyUser u
                JOIN dbo.PermissionUsers p ON p.Oid=u.Oid
                JOIN dbo.PermissionPolicyUserUsers_PermissionPolicyRoleRoles link ON link.Users=u.Oid
                JOIN dbo.PermissionPolicyRole r ON r.Oid=link.Roles
                WHERE u.Oid=@user AND u.IsActive=1 AND u.GCRecord IS NULL
                  AND r.GCRecord IS NULL AND r.IsAdministrative=1
              )
            ORDER BY w.ID
            """;
        cmd.Parameters.Add("@user",SqlDbType.UniqueIdentifier).Value = user;
        await using var rows = await cmd.ExecuteReaderAsync(ct);
        List<long> reports = [], counts = [];
        while (await rows.ReadAsync(ct))
        {
            var id = Convert.ToInt64(rows[0]);
            if (id <= 0) continue;
            if (rows[1] is true) reports.Add(id);
            if (rows[2] is true) counts.Add(id);
        }
        if (reports.Count == 0 && counts.Count == 0) return null;
        return new(user,WarehouseModules.All.ToArray(),reports.ToArray(),counts.ToArray(),counts.ToArray(),counts.ToArray(),counts.ToArray());
    }
}
