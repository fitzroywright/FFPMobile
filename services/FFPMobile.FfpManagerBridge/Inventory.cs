using System.Data;
using Microsoft.Data.SqlClient;

namespace FFPMobile.FfpManagerBridge;

public record WarehouseOption(long Id, string Code, string Name, bool DemoData = false);
public record InventoryRow(long Id, string? Code, string Name, string Unit, string? Condition,
    DateTime? Expiry, decimal OnHand, decimal? OnOrder, decimal? Available, int Lines,
    long? ContainerId = null, string? Container = null, string? Serial = null, string? Description = null,
    string? Purpose = null, string? LotNumber = null, DateTime? DateReceived = null, long? BatchId = null,
    string? Category = null, string? SubCategory = null, string? Location = null, bool MultipleLocations = false, string? Bin = null);
public record InventoryPage(long WarehouseId, DateTimeOffset RetrievedAt, int Page, int Size,
    int? Total, IReadOnlyList<InventoryRow> Rows, bool DemoData = false);
public record InventoryQuery(long Warehouse, long? Item, bool Containers, int Page = 1, int Size = 30,
    string? Search = null, string? Unit = null, string? Condition = null,
    DateOnly? From = null, DateOnly? Through = null, string Sort = "name", bool Records = false, string? ContainerNo = null,
    string? Category = null, string? SubCategory = null, DateOnly? ReceivedFrom = null, DateOnly? ReceivedThrough = null, string? Location = null, string? Bin = null)
{
    public bool Valid => Warehouse > 0 && Item is not <= 0 && (!Containers || Item.HasValue)
        && Page is > 0 and <= 100000 && Size is > 0 and <= 100
        && Search?.Length is not > 120 && Unit?.Length is not > 80 && Condition?.Length is not > 80 && ContainerNo?.Length is not > 80
        && Category?.Length is not > 80 && SubCategory?.Length is not > 80
        && Location?.Length is not > 20 && Bin?.Length is not > 20
        && Sort is "location" or "bin" or "name" or "expiry" or "quantity" && !(Through < From) && Through != DateOnly.MaxValue
        && !(ReceivedThrough < ReceivedFrom) && ReceivedThrough != DateOnly.MaxValue;
}

public interface IInventoryReader
{
    Task<IReadOnlyList<WarehouseOption>> WarehousesAsync(IReadOnlyList<long> ids, CancellationToken ct);
    Task<InventoryPage> ReadAsync(InventoryQuery query, CancellationToken ct);
    Task<bool> ReadyAsync(CancellationToken ct);
}

public sealed partial class ManagerInventoryReader(Func<CancellationToken, Task<string>> connection,
    bool trustDevelopmentCertificate = false, bool useValidatedSqlPolicy = false) : IInventoryReader
{
    private async Task<SqlConnection> OpenAsync(CancellationToken ct)
    {
        var settings = new SqlConnectionStringBuilder(await connection(ct)) {
            ApplicationIntent = ApplicationIntent.ReadOnly, ConnectTimeout = 5,
            Encrypt = SqlConnectionEncryptOption.Mandatory,
            PersistSecurityInfo = false, ApplicationName = "Warehouse Inventory"
        };
        if (!useValidatedSqlPolicy) settings.TrustServerCertificate = trustDevelopmentCertificate;
        var db = new SqlConnection(settings.ConnectionString);
        try
        {
            await db.OpenAsync(ct);
            using var check = db.CreateCommand();
            check.CommandTimeout = 4;
            check.CommandText = """
                SELECT CASE WHEN IS_SRVROLEMEMBER('sysadmin')=0 AND IS_MEMBER('db_owner')=0
                  AND NOT EXISTS (
                    SELECT 1 FROM (VALUES ('Inventory'),('Warehouses'),('UnitsOfMeasure'),
                      ('InventoryCategories'),('InventorySubCategories'),('ConditionTypes'),('InventoryPurposes')) objects(obj)
                    WHERE ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','SELECT'),0)<>1
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','UPDATE'),1)<>0
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','INSERT'),1)<>0
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','DELETE'),1)<>0
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','ALTER'),1)<>0
                  ) THEN 1 ELSE 0 END
                """;
            if (!Equals(await check.ExecuteScalarAsync(ct), 1))
                throw new InvalidOperationException("A read-only inventory principal is required.");
            return db;
        }
        catch { await db.DisposeAsync(); throw; }
    }

    public async Task<bool> ReadyAsync(CancellationToken ct)
    {
        await using var db = await OpenAsync(ct);
        return true;
    }

    public async Task<IReadOnlyList<WarehouseOption>> WarehousesAsync(IReadOnlyList<long> ids, CancellationToken ct)
    {
        if (ids.Count == 0) return [];
        if (ids.Count > 1000) throw new InvalidOperationException();
        await using var db = await OpenAsync(ct);
        using var cmd = db.CreateCommand();
        cmd.CommandTimeout = 8;
        var names = ids.Select((id,i) => {
            var parameter = cmd.Parameters.Add("@w" + i, SqlDbType.BigInt);
            parameter.Value = id;
            return parameter.ParameterName;
        });
        cmd.CommandText = "SELECT ID,Code,Name FROM Warehouses WHERE ShowInWarehouseReports=1 AND ID IN (" +
            string.Join(",",names) + ") ORDER BY Code,ID";
        using var r = await cmd.ExecuteReaderAsync(ct);
        var results = new List<WarehouseOption>();
        while (await r.ReadAsync(ct)) results.Add(new(Convert.ToInt64(r[0]),r.GetString(1),r.GetString(2)));
        return results;
    }

    // Warehouse.Inventory -> InventoryData.GetInventoryBalances. Keep dates, conditions and units separate.
    // BatchId identifies the current group, never a permanent catalog identifier.
    private const string Stock = """
WITH Stock AS (
    SELECT i.ID, i.Code, i.Name, i.SortCode, i.Description, i.SerialNo, i.ContainerNo, i.ContainerID,
           i.WarehouseID, NULLIF(LTRIM(RTRIM(i.Location)), '') AS StorageLocation, NULLIF(LTRIM(RTRIM(i.[Bin])), '') AS StorageBin,
           c.Name AS Category, sc.Name AS SubCategory, u.Name AS UnitName,
           i.UnitOfMeasureID, i.ConditionTypeID, t.Name AS ConditionName, i.ExpiryDate,
           i.OnHand, i.OnOrder, i.Available, i.LotNo, i.DateReceived, p.Name AS Purpose
    FROM Inventory i
    INNER JOIN InventoryCategories c ON c.ID=i.CategoryID
    INNER JOIN InventorySubCategories sc ON sc.ID=i.SubCategoryID
    INNER JOIN UnitsOfMeasure u ON u.ID=i.UnitOfMeasureID
    LEFT JOIN ConditionTypes t ON t.ID=i.ConditionTypeID
    LEFT JOIN InventoryPurposes p ON p.ID=i.PurposeID
    INNER JOIN Warehouses w ON w.ID=i.WarehouseID
    WHERE i.GCRecord IS NULL AND i.OnHand<>0 AND i.WarehouseID=@warehouse
      AND w.ShowInWarehouseReports=1
), Batches AS (
    SELECT *, MIN(ID) OVER (PARTITION BY WarehouseID,Category,SubCategory,SortCode,Name,
        UnitOfMeasureID,ConditionTypeID,ExpiryDate,StorageLocation,StorageBin) AS BatchId
    FROM Stock
)
""";
    private const string Summary = """
SELECT BatchId AS Id, CASE WHEN COUNT(*)=1 THEN MAX(Code) END AS Code,
       Name, UnitName, ConditionName, ExpiryDate,
       SUM(OnHand) AS OnHand,
       CASE WHEN COUNT(OnOrder)=COUNT(*) THEN SUM(OnOrder) END AS OnOrder,
       CASE WHEN COUNT(Available)=COUNT(*) THEN SUM(Available) END AS Available,
       COUNT(*) AS Lines, COUNT(*) OVER() AS Total, Category, SubCategory,
       StorageLocation,0 AS MultipleLocations,StorageBin
FROM Batches
WHERE (@id IS NULL OR BatchId=@id)
  AND (@location IS NULL OR StorageLocation=@location)
  AND (@bin IS NULL OR StorageBin=@bin)
  AND (@unit IS NULL OR UnitName=@unit)
  AND (@condition IS NULL OR ConditionName=@condition)
  AND (@containerNo IS NULL OR ContainerNo=@containerNo)
  AND (@category IS NULL OR Category=@category)
  AND (@subCategory IS NULL OR SubCategory=@subCategory)
  AND (@receivedFrom IS NULL OR DateReceived>=@receivedFrom)
  AND (@receivedUntil IS NULL OR DateReceived<@receivedUntil)
  AND (@from IS NULL OR ExpiryDate>=@from)
  AND (@until IS NULL OR ExpiryDate<@until)
GROUP BY BatchId,Name,UnitName,ConditionName,ExpiryDate,Category,SubCategory,SortCode,WarehouseID,StorageLocation,StorageBin
HAVING @search IS NULL OR MAX(CASE WHEN CHARINDEX(@search,Name)>0 OR CHARINDEX(@search,Code)>0
   OR CHARINDEX(@search,Description)>0 THEN 1 ELSE 0 END)=1
""";
    private const string Detail = """
SELECT ID,Code,Name,UnitName,ConditionName,ExpiryDate,OnHand,OnOrder,Available,
       ContainerID,ContainerNo,SerialNo,Description,Purpose,LotNo,DateReceived,BatchId,COUNT(*) OVER() AS Total, Category, SubCategory,
       StorageLocation,0 AS MultipleLocations,StorageBin
FROM Batches WHERE (@id IS NULL OR BatchId=@id)
  AND (@location IS NULL OR StorageLocation=@location)
  AND (@bin IS NULL OR StorageBin=@bin)
  AND (@unit IS NULL OR UnitName=@unit)
  AND (@condition IS NULL OR ConditionName=@condition)
  AND (@containerNo IS NULL OR ContainerNo=@containerNo)
  AND (@category IS NULL OR Category=@category)
  AND (@subCategory IS NULL OR SubCategory=@subCategory)
  AND (@receivedFrom IS NULL OR DateReceived>=@receivedFrom)
  AND (@receivedUntil IS NULL OR DateReceived<@receivedUntil)
  AND (@from IS NULL OR ExpiryDate>=@from)
  AND (@until IS NULL OR ExpiryDate<@until)
  AND (@search IS NULL OR CHARINDEX(@search,Name)>0 OR CHARINDEX(@search,Code)>0
       OR CHARINDEX(@search,Description)>0 OR CHARINDEX(@search,ContainerNo)>0
       OR CHARINDEX(@search,LotNo)>0 OR CHARINDEX(@search,Purpose)>0 OR CHARINDEX(@search,SerialNo)>0)
""";

    public async Task<InventoryPage> ReadAsync(InventoryQuery query, CancellationToken ct)
    {
        if (!query.Valid) throw new ArgumentException(nameof(query));
        await using var db = await OpenAsync(ct);
        using var cmd = db.CreateCommand();
        cmd.CommandTimeout = 10;
        var order = query.Containers ? "ID" : query.Sort switch {
            "location" => "StorageLocation,StorageBin,SortCode,Id",
            "bin" => "StorageBin,StorageLocation,SortCode,Id",
            "expiry" => "ExpiryDate,Id", "quantity" => "OnHand DESC,Id", _ => "WarehouseID,SubCategory,SortCode,Id"
        };
        cmd.CommandText = Stock + "\n" + (query.Containers || query.Records ? Detail : Summary) +
            "\nORDER BY " + order + " OFFSET @offset ROWS FETCH NEXT @size ROWS ONLY";
        void Add(string key, SqlDbType type, object? value) =>
            cmd.Parameters.Add(key, type).Value = value ?? DBNull.Value;
        Add("@warehouse", SqlDbType.BigInt, query.Warehouse);
        Add("@id", SqlDbType.BigInt, query.Item);
        Add("@unit", SqlDbType.NVarChar, query.Unit);
        Add("@condition", SqlDbType.NVarChar, query.Condition);
        Add("@containerNo", SqlDbType.NVarChar, query.ContainerNo);
        Add("@category", SqlDbType.NVarChar, query.Category);
        Add("@subCategory", SqlDbType.NVarChar, query.SubCategory);
        Add("@location", SqlDbType.VarChar, query.Location);
        Add("@bin", SqlDbType.VarChar, query.Bin);
        Add("@search", SqlDbType.NVarChar, query.Search);
        Add("@receivedFrom", SqlDbType.Date, query.ReceivedFrom?.ToDateTime(TimeOnly.MinValue));
        Add("@receivedUntil", SqlDbType.Date, query.ReceivedThrough?.AddDays(1).ToDateTime(TimeOnly.MinValue));
        Add("@from", SqlDbType.Date, query.From?.ToDateTime(TimeOnly.MinValue));
        Add("@until", SqlDbType.Date, query.Through?.AddDays(1).ToDateTime(TimeOnly.MinValue));
        Add("@offset", SqlDbType.Int, (query.Page-1)*query.Size);
        Add("@size", SqlDbType.Int, query.Size);
        using var r = await cmd.ExecuteReaderAsync(ct);
        var rows = new List<InventoryRow>();
        int? total = query.Page == 1 ? 0 : null;
        string? Text(int n) => r.IsDBNull(n) ? null : r.GetString(n);
        decimal? Qty(int n) => r.IsDBNull(n) ? null : Convert.ToDecimal(r[n]);
        while (await r.ReadAsync(ct))
        {
            total = (int)r["Total"];
            var details = query.Containers || query.Records;
            rows.Add(new(Convert.ToInt64(r[0]),Text(1),r.GetString(2),r.GetString(3),Text(4),
                r.IsDBNull(5) ? null : r.GetDateTime(5),Convert.ToDecimal(r[6]),Qty(7),Qty(8),
                details ? 1 : r.GetInt32(9), details && !r.IsDBNull(9) ? Convert.ToInt64(r[9]) : null,
                details ? Text(10) : null,details ? Text(11) : null,details ? Text(12) : null,
                details ? Text(13) : null, details ? Text(14) : null,
                details && !r.IsDBNull(15) ? r.GetDateTime(15) : null,
                details ? Convert.ToInt64(r[16]) : null,
                r["Category"] as string, r["SubCategory"] as string,
                r["StorageLocation"] as string, (int)r["MultipleLocations"] == 1, r["StorageBin"] as string));
        }
        return new(query.Warehouse,DateTimeOffset.UtcNow,query.Page,query.Size,total,rows);
    }
}
