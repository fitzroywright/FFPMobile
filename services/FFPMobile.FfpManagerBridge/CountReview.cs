using System.Data;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Data.SqlClient;

namespace FFPMobile.FfpManagerBridge;

public sealed record CountState(long WarehouseId,long SheetId,string Number,bool Posted,bool Locked,
    Guid? SubmissionId,long Sequence,string? Reason,DateTimeOffset? ReturnedUtc)
{
    public bool CanReturn { get; init; }
    public string Status => Posted ? "Posted" : Locked ? "Locked" : ReturnedUtc!=null ? "Returned" :
        SubmissionId!=null ? "Submitted" : "Open";

    // A return can change the workflow without touching a single ERP line.
    public string Revision(string prepared) => ReturnedUtc==null ? prepared :
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(
            FormattableString.Invariant($"{prepared}:{SubmissionId:D}:{ReturnedUtc.Value.UtcTicks}"))));
}

public sealed record CountReturn(string Reason);

public interface ICountReview
{
    Task<List<CountState>> StatesAsync(IReadOnlyList<long> warehouses,long? sheet,bool demo,CancellationToken ct);
    Task ReturnAsync(CountActor actor,long warehouse,long sheet,Guid submission,string reason,bool demo,CancellationToken ct);
}

public sealed partial class SqlCountProcessing : ICountReview
{
    public async Task<List<CountState>> StatesAsync(IReadOnlyList<long> warehouses,long? sheet,bool demo,CancellationToken ct)
    {
        await using var db=await OpenAsync(ct);
        return await States(db,null,warehouses,sheet,demo,ct);
    }

    private static async Task<List<CountState>> States(SqlConnection db,SqlTransaction? tx,
        IReadOnlyList<long> warehouses,long? sheet,bool demo,CancellationToken ct)
    {
        if (warehouses.Count is 0 or >1000) throw new CountDenied();
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        var args=warehouses.Select((id,index)=>{
            var p=cmd.Parameters.Add("@w"+index,SqlDbType.BigInt);
            p.Value=id;
            return p.ParameterName;
        });
        cmd.CommandText="SELECT COL_LENGTH('dbo.CountSheets','StockCountEventID')";
        bool eventSchema=await cmd.ExecuteScalarAsync(ct) is not DBNull;
        cmd.CommandText="""
            SELECT WarehouseID,SheetID,CountSheetNo,IsPosted,Locked,SubmissionID,
                   SubmissionNumber,Reason,ReturnedUtc
            FROM dbo.MobileCountStatus
            WHERE (DemoData IS NULL OR DemoData=@demo)
              AND (@sheet IS NULL OR SheetID=@sheet)
              AND (IsPosted=0 OR (IsPosted=1 AND SubmissionID IS NOT NULL))
            """+" AND WarehouseID IN ("+string.Join(",",args)+")";
        if (eventSchema) cmd.CommandText += " AND EXISTS (SELECT 1 FROM dbo.CountSheets s WHERE s.ID=MobileCountStatus.SheetID AND s.StockCountEventID IS NULL)";
        cmd.Parameters.Add("@demo",SqlDbType.Bit).Value=demo;
        cmd.Parameters.Add("@sheet",SqlDbType.BigInt).Value=(object?)sheet ?? DBNull.Value;
        await using var r=await cmd.ExecuteReaderAsync(ct);
        List<CountState> states=[];
        while (await r.ReadAsync(ct))
            states.Add(new(Convert.ToInt64(r[0]),r.GetInt64(1),r[2].ToString() ?? "",r.GetBoolean(3),
                r.GetBoolean(4),r.IsDBNull(5)?null:r.GetGuid(5),r.GetInt64(6),r.IsDBNull(7)?null:r.GetString(7),
                r.IsDBNull(8)?null:DateTime.SpecifyKind(r.GetDateTime(8),DateTimeKind.Utc)));
        return states;
    }

    public async Task ReturnAsync(CountActor actor,long warehouse,long sheet,Guid submission,
        string reason,bool demo,CancellationToken ct)
    {
        if (!(await permissions.CountReturnWarehousesAsync(actor.Employee,ct)).Contains(warehouse)) throw new CountDenied();
        await using var db=await OpenAsync(ct);
        using var cmd=db.CreateCommand();
        cmd.CommandType=CommandType.StoredProcedure;
        cmd.CommandText="dbo.ReturnMobileCount";
        cmd.Parameters.AddWithValue("@sheet",sheet);
        cmd.Parameters.AddWithValue("@warehouse",warehouse);
        cmd.Parameters.AddWithValue("@submission",submission);
        cmd.Parameters.AddWithValue("@reason",reason);
        cmd.Parameters.AddWithValue("@actor",actor.Employee.AccountId);
        cmd.Parameters.AddWithValue("@device",actor.Installation);
        cmd.Parameters.AddWithValue("@demo",demo);
        try { await cmd.ExecuteNonQueryAsync(ct); }
        catch(SqlException e) when (e.Number==51001) { throw new CountConflict(); }
    }
}
