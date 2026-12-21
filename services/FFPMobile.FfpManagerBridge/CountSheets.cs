using System.Data;
using Microsoft.Data.SqlClient;

namespace FFPMobile.FfpManagerBridge;

public record CountHeader(long Id,long WarehouseId,string Warehouse,string Number,string Name,string? Description,
    string? Date,int Lines,bool DemoData = false);
public record BlindLine(long Id,string? ProductNo,string Name,string? Description,string? Unit,
    string? Condition,string? Expiry);
public record BlindSheet(CountHeader Header,IReadOnlyList<BlindLine> Items);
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
        WHERE s.GCRecord IS NULL AND ISNULL(s.IsDeleted,0)=0 AND s.IsPosted=0
        """;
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
        cmd.CommandText = Headers + " AND s.WarehouseID IN ("+string.Join(",",parameters)+") ORDER BY s.ID DESC";
        await using var rows = await cmd.ExecuteReaderAsync(ct);
        List<CountHeader> result = [];
        while (await rows.ReadAsync(ct)) result.Add(Header(rows));
        return result;
    }

    public async Task<BlindSheet?> OpenSheetAsync(long warehouse,long sheet,CancellationToken ct)
    {
        await using var db = await OpenAsync(ct);
        await using var tx = await db.BeginTransactionAsync(IsolationLevel.Serializable,ct);
        using var cmd = db.CreateCommand();
        cmd.Transaction = (SqlTransaction)tx;
        cmd.CommandText = Headers + " AND s.WarehouseID=@warehouse AND s.ID=@sheet";
        cmd.Parameters.Add("@warehouse",SqlDbType.BigInt).Value = warehouse;
        cmd.Parameters.Add("@sheet",SqlDbType.BigInt).Value = sheet;
        CountHeader header;
        await using (var rows = await cmd.ExecuteReaderAsync(ct))
        {
            if (!await rows.ReadAsync(ct)) return null;
            header = Header(rows);
        }
        cmd.CommandText = """
            SELECT l.ID,l.ProductNo,l.Name,l.Description,u.Name,c.Name,CONVERT(char(10),l.ExpiryDate,23)
            FROM CountSheetItems l
            LEFT JOIN UnitsOfMeasure u ON l.UnitOfMeasureID=u.ID
            LEFT JOIN ConditionTypes c ON l.ConditionTypeID=c.ID
            WHERE l.CountSheetID=@sheet AND l.GCRecord IS NULL ORDER BY l.Name,l.ID
            """;
        List<BlindLine> items = [];
        await using (var rows = await cmd.ExecuteReaderAsync(ct))
        {
            while (await rows.ReadAsync(ct))
                items.Add(new(Convert.ToInt64(rows[0]),Text(rows,1),Text(rows,2) ?? "",Text(rows,3),
                    Text(rows,4),Text(rows,5),Text(rows,6)));
        }
        await tx.CommitAsync(ct);
        return new(header,items);
    }
}
