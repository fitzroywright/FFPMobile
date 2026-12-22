using System.Data;
using System.Text.Json.Serialization;
using Microsoft.Data.SqlClient;

namespace FFPMobile.FfpManagerBridge;

public record CountHeader(long Id,long WarehouseId,string Warehouse,string Number,string Name,string? Description,
    string? Date,int Lines,bool DemoData = false,[property:System.Text.Json.Serialization.JsonIgnore(Condition=System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)] TeamScope? Team = null);
public record BlindLine(long Id,string? ProductNo,string Name,string? Description,string? Unit,
    string? Condition,string? Expiry,long? UnitId = null,long? ConditionId = null,
    string? Code = null,string[]? Codes = null,
    [property:JsonIgnore(Condition=JsonIgnoreCondition.WhenWritingNull)] string? Location = null,
    [property:JsonIgnore(Condition=JsonIgnoreCondition.WhenWritingNull)] string? Bin = null,
    [property:JsonIgnore(Condition=JsonIgnoreCondition.WhenWritingDefault)] bool MultipleStoragePositions = false)
{
    public CountIdentity Identity() => new(Name,Description ?? "",UnitId,ConditionId,Expiry);
}
public sealed record CountIdentity(string Name,string Description,long? UnitId,long? ConditionId,string? Expiry);
public record CountReference(long Id,string Name);
public record BlindSheet(CountHeader Header,IReadOnlyList<BlindLine> Items,
    IReadOnlyList<BlindLine>? Catalogue = null,IReadOnlyList<CountReference>? Units = null,
    IReadOnlyList<CountReference>? Conditions = null,string? Revision = null,string? StageId = null,
    bool CanSubmit = false,bool? RequireComplete = null,bool CanAdd = false,
    Dictionary<long,string>? Previous = null,List<long>? ReadOnlyLines = null);
public interface ICountSheetReader
{
    Task<IReadOnlyList<CountHeader>> ListSheetsAsync(IReadOnlyList<long> ids,CancellationToken ct);
    Task<BlindSheet?> OpenSheetAsync(long warehouse,long sheet,CancellationToken ct);
}

public sealed partial class ManagerInventoryReader : ICountSheetReader
{
    // CountSheet.CountSheetItems only. Never project balances, previous counts or unit costs.
    private const string Headers = """
        SELECT s.ID,s.WarehouseID,w.Name,s.CountSheetNo,s.Name,s.Description,
               CONVERT(char(10),s.DateCounted,23),
               (SELECT COUNT(*) FROM CountSheetItems l WHERE l.CountSheetID=s.ID AND l.GCRecord IS NULL)
        FROM CountSheets s JOIN Warehouses w ON w.ID=s.WarehouseID
        WHERE s.GCRecord IS NULL AND ISNULL(s.IsDeleted,0)=0 AND s.IsPosted=0 AND ISNULL(s.IsInventoryLocked,0)=0
        """;
    // An event sheet cannot be processed through the submission-order contract.
    // The same guard runs in the serializable transaction used by queued retries.
    private static async Task<string> LegacyHeadersAsync(SqlCommand cmd,CancellationToken ct)
    {
        cmd.CommandText = "SELECT COL_LENGTH('dbo.CountSheets','StockCountEventID')";
        return await cmd.ExecuteScalarAsync(ct) is DBNull ? Headers :
            Headers + " AND s.StockCountEventID IS NULL";
    }

    private static string? Text(SqlDataReader r,int index) => r.IsDBNull(index) ? null : r.GetValue(index).ToString();
    private static CountHeader Header(SqlDataReader r) => new(Convert.ToInt64(r[0]),Convert.ToInt64(r[1]),
        Text(r,2) ?? "",Text(r,3) ?? "",Text(r,4) ?? "",Text(r,5),Text(r,6),r.GetInt32(7));

    public async Task<IReadOnlyList<CountHeader>> ListSheetsAsync(IReadOnlyList<long> ids,CancellationToken ct)
    {
        if (ids.Count == 0) return [];
        if (ids.Count > 1000) throw new InvalidOperationException();
        await using var db = await OpenAsync(ct);
        using var cmd = db.CreateCommand();
        var parameters = ids.Select((id,index) => {
            var p = cmd.Parameters.Add("@w"+index,SqlDbType.BigInt);
            p.Value = id;
            return p.ParameterName;
        });
        cmd.CommandText = await LegacyHeadersAsync(cmd,ct) + " AND s.WarehouseID IN ("+string.Join(",",parameters)+") ORDER BY s.ID DESC";
        await using var rows = await cmd.ExecuteReaderAsync(ct);
        List<CountHeader> result = [];
        while (await rows.ReadAsync(ct)) result.Add(Header(rows));
        return result;
    }

    public async Task<BlindSheet?> OpenSheetAsync(long warehouse,long sheet,CancellationToken ct)
    {
        await using var db = await OpenAsync(ct);
        await using var tx = await db.BeginTransactionAsync(IsolationLevel.Serializable,ct);
        var result = await ReadLockedAsync(db,(SqlTransaction)tx,warehouse,sheet,ct);
        await tx.CommitAsync(ct);
        return result;
    }

    internal static async Task<BlindSheet?> ReadLockedAsync(SqlConnection db,SqlTransaction tx,
        long warehouse,long sheet,CancellationToken ct)
    {
        using var cmd = db.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = await LegacyHeadersAsync(cmd,ct) + " AND s.WarehouseID=@warehouse AND s.ID=@sheet";
        cmd.Parameters.Add("@warehouse",SqlDbType.BigInt).Value = warehouse;
        cmd.Parameters.Add("@sheet",SqlDbType.BigInt).Value = sheet;
        CountHeader header;
        await using (var rows = await cmd.ExecuteReaderAsync(ct))
        {
            if (!await rows.ReadAsync(ct)) return null;
            header = Header(rows);
        }
        cmd.CommandText = """
            SELECT l.ID,l.ProductNo,l.Name,l.Description,u.Name,c.Name,CONVERT(char(10),l.ExpiryDate,23),
                   l.UnitOfMeasureID,l.ConditionTypeID,l.OptimisticLockField,l.Code
            FROM CountSheetItems l
            LEFT JOIN UnitsOfMeasure u ON l.UnitOfMeasureID=u.ID
            LEFT JOIN ConditionTypes c ON l.ConditionTypeID=c.ID
            WHERE l.CountSheetID=@sheet AND l.GCRecord IS NULL ORDER BY l.Name,l.ID
            """;
        List<BlindLine> items = [];
        List<int?> versions = [];
        static long? Key(SqlDataReader r,int n) => r.IsDBNull(n) ? null : Convert.ToInt64(r[n]);
        await using (var rows = await cmd.ExecuteReaderAsync(ct))
        {
            while (await rows.ReadAsync(ct))
            {
                versions.Add(rows.IsDBNull(9) ? null : Convert.ToInt32(rows[9]));
                items.Add(new(Convert.ToInt64(rows[0]),Text(rows,1),Text(rows,2) ?? "",Text(rows,3),
                    Text(rows,4),Text(rows,5),Text(rows,6),Key(rows,7),Key(rows,8),Text(rows,10)));
            }
        }
        // Same scope and identity as StockCount.GetInventorySnapshotView. Code is
        // never inferred from ProductNo. One snapshot line can have several codes.
        var (catalogue,units,conditions)=await ReferencesAsync(cmd,ct);
        var revision = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(
            System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new { header, items, versions })));
        return new(header,MapCodes(items,catalogue),catalogue,units,conditions,revision);
    }

    internal static async Task<(List<BlindLine>,List<CountReference>,List<CountReference>)> ReferencesAsync(
        SqlCommand cmd,CancellationToken ct)
    {
        static long? Key(SqlDataReader r,int n) => r.IsDBNull(n) ? null : Convert.ToInt64(r[n]);
        cmd.CommandText = """
            SELECT i.ID,i.Code,i.Name,i.Description,u.Name,c.Name,CONVERT(char(10),i.ExpiryDate,23),
                   i.UnitOfMeasureID,i.ConditionTypeID,i.Location,i.[Bin]
            FROM Inventory i JOIN CountSheets s ON s.ID=@sheet AND i.WarehouseID=s.WarehouseID
            LEFT JOIN UnitsOfMeasure u ON u.ID=i.UnitOfMeasureID
            LEFT JOIN ConditionTypes c ON c.ID=i.ConditionTypeID
            WHERE i.GCRecord IS NULL AND i.IsActive=1 AND s.WarehouseID=@warehouse
              AND (s.CycleCodeID IS NULL OR i.CycleCodeID=s.CycleCodeID)
            ORDER BY i.ID
            """;
        List<BlindLine> catalogue = [];
        await using (var rows = await cmd.ExecuteReaderAsync(ct))
        {
            while (await rows.ReadAsync(ct))
                catalogue.Add(new(Convert.ToInt64(rows[0]),null,Text(rows,2) ?? "Name Missing",
                    Text(rows,3) ?? "Description Missing",Text(rows,4),Text(rows,5),Text(rows,6),
                    Key(rows,7),Key(rows,8),Text(rows,1),Location:Text(rows,9),Bin:Text(rows,10)));
        }
        async Task<List<CountReference>> References(string sql)
        {
            cmd.CommandText = sql;
            List<CountReference> result = [];
            await using var rows = await cmd.ExecuteReaderAsync(ct);
            while (await rows.ReadAsync(ct)) result.Add(new(Convert.ToInt64(rows[0]),rows.GetString(1)));
            return result;
        }
        var units = await References("SELECT ID,Name FROM UnitsOfMeasure WHERE Name IS NOT NULL ORDER BY Name,ID");
        var conditions = await References("SELECT ID,Name FROM ConditionTypes WHERE Name IS NOT NULL ORDER BY Name,ID");
        return (catalogue,units,conditions);
    }

    public static BlindLine[] MapCodes(IEnumerable<BlindLine> lines,IEnumerable<BlindLine> inventory)
    {
        var byIdentity = inventory.ToLookup(x => x.Identity());
        return lines.Select(line => {
            var sources = byIdentity[line.Identity()];
            var matches = !string.IsNullOrWhiteSpace(line.Code) ? new[] { line.Code } :
                sources.Where(x => !string.IsNullOrWhiteSpace(x.Code)).Select(x => x.Code!)
                    .Distinct(StringComparer.Ordinal).Order(StringComparer.Ordinal).ToArray();
            // A legacy snapshot groups several inventory rows. Never infer a particular bin from one row.
            var positions = sources.Select(x => (x.Location,x.Bin)).Distinct().Take(2).ToArray();
            return line with { Code = matches.Length == 1 ? matches[0] : null, Codes = matches,
                Location = positions.Length == 1 ? positions[0].Location : null,
                Bin = positions.Length == 1 ? positions[0].Bin : null,
                MultipleStoragePositions = positions.Length > 1 };
        }).ToArray();
    }
}