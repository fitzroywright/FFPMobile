using System.Data;
using System.Globalization;
using System.Security.Cryptography;
using System.Text.Json;
using System.Xml.Linq;
using Microsoft.Data.SqlClient;

[assembly:System.Runtime.CompilerServices.InternalsVisibleTo("FFPMobile.Api.Tests")]
namespace FFPMobile.FfpManagerBridge;

public sealed record TeamScope(long SheetId, int AssignmentId, string EventName, string PairName,
    string Side, string? Location, string? Bin, string Leader, string[] Members);

public sealed partial class SqlCountProcessing
{
    // Stable public work IDs keep legacy offline keys and each A/B assignment disjoint.
    public const long TeamBase = 1L << 52;
    public static long WorkId(int assignment, bool sideA) =>
        assignment > 0 ? TeamBase + 2L * assignment + (sideA ? 0 : 1) : throw new CountConflict();

    private async Task<Guid> Leader(CountActor actor,CancellationToken ct) =>
        await permissions.VerifiedUserAsync(actor.Employee,ct) ?? throw new CountDenied();

    public async Task<List<CountHeader>> Assignments(CountActor actor,IReadOnlyList<long> warehouses,CancellationToken ct)
    {
        await using var db=await OpenAsync(ct);
        using var cmd=db.CreateCommand();
        cmd.CommandText="SELECT OBJECT_ID('dbo.MobileTeamWork','V')";
        if (await cmd.ExecuteScalarAsync(ct) is DBNull) return [];
        var user=await Leader(actor,ct);
        return await TeamHeaders(db,null,user,warehouses,null,ct);
    }

    private static async Task<List<CountHeader>> TeamHeaders(SqlConnection db,SqlTransaction? tx,
        Guid user,IReadOnlyList<long> warehouses,long? work,CancellationToken ct)
    {
        if (warehouses.Count is 0 or >1000) throw new CountDenied();
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        var ids=warehouses.Select((id,n)=>{
            var name="@wh"+n;
            cmd.Parameters.Add(name,SqlDbType.BigInt).Value=id;
            return name;
        });
        cmd.CommandText="""
            SELECT AssignmentID,SideA,SheetID,WarehouseID,Warehouse,SheetNo,SheetName,Description,
                CountDate,EventName,PairName,Location,Bin,LeaderName,Members,LineCount
            FROM dbo.MobileTeamWork WHERE LeaderAccount=@leader AND (@work IS NULL OR WorkID=@work)
                AND WarehouseID IN (
            """ +string.Join(",",ids)+") ORDER BY Warehouse,SheetID,AssignmentID";
        cmd.Parameters.AddWithValue("@leader",user);
        cmd.Parameters.Add("@work",SqlDbType.BigInt).Value=(object?)work ?? DBNull.Value;
        await using var r=await cmd.ExecuteReaderAsync(ct);
        var list=new List<CountHeader>();
        while(await r.ReadAsync(ct))
        {
            var team=new TeamScope(r.GetInt64(2),r.GetInt32(0),r.GetString(9),r.GetString(10),
                r.GetBoolean(1)?"A":"B",r[11] as string,r[12] as string,r[13] as string ?? "",
                (r[14] as string ?? "").Split('|',StringSplitOptions.RemoveEmptyEntries));
            list.Add(new(WorkId(team.AssignmentId,r.GetBoolean(1)),Convert.ToInt64(r[3]),r.GetString(4),
                r[5].ToString()!,r[6].ToString()!,r[7] as string,r[8] as string,r.GetInt32(15),Team:team));
        }
        return list;
    }

    public async Task<BlindSheet> TeamSheet(CountActor actor,long warehouse,long work,CancellationToken ct)
    {
        var user=await Leader(actor,ct);
        var submit=await Allowed(actor,warehouse,ct);
        await using var db=await OpenAsync(ct);
        await using var tx=(SqlTransaction)await db.BeginTransactionAsync(IsolationLevel.Serializable,ct);
        var add=submit && (await permissions.CountAdditionWarehousesAsync(actor.Employee,ct)).Contains(warehouse);
        var sheet=await ReadTeam(db,tx,user,warehouse,work,add,ct);
        await tx.CommitAsync(ct);
        return sheet with { CanSubmit=submit && sheet.CanSubmit };
    }

    internal static async Task<BlindSheet> ReadTeam(SqlConnection db,SqlTransaction tx,Guid user,
        long warehouse,long work,bool add,CancellationToken ct)
    {
        var header=(await TeamHeaders(db,tx,user,[warehouse],work,ct)).SingleOrDefault() ?? throw new CountDenied();
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        cmd.CommandText="""
            SELECT ItemID,ProductNo,ItemName,Description,UnitName,ConditionName,Expiry,
                UnitID,ConditionID,Code,OwnQuantity,CanEnter,RoundNo,ReviewNo,LineVersion,AssignmentVersion
            FROM dbo.MobileTeamLines WHERE LeaderAccount=@user AND WorkID=@work ORDER BY ItemID;
            SELECT ItemID,Code FROM dbo.MobileTeamCodes WHERE LeaderAccount=@user AND WorkID=@work;
            """;
        cmd.Parameters.AddWithValue("@user",user);
        cmd.Parameters.AddWithValue("@work",work);
        var lines=new List<BlindLine>();
        var prior=new Dictionary<long,string>();
        var closed=new List<long>();
        var versions=new List<object>();
        await using var r=await cmd.ExecuteReaderAsync(ct);
        while(await r.ReadAsync(ct))
        {
            var id=r.GetInt64(0);
            lines.Add(new(id,r[1] as string,r.GetString(2),r[3] as string,r[4] as string,
                r[5] as string,r[6] as string,r.IsDBNull(7)?null:Convert.ToInt64(r[7]),
                r.IsDBNull(8)?null:Convert.ToInt64(r[8]),r[9] as string,
                Location:header.Team!.Location,Bin:header.Team.Bin));
            if(!r.IsDBNull(10)) prior[id]=r.GetDecimal(10).ToString("0.####",CultureInfo.InvariantCulture);
            if(!r.GetBoolean(11)) closed.Add(id);
            versions.Add(new { round=r.GetInt32(12), review=r.GetInt32(13), line=r[14], assignment=r[15] });
        }
        if(lines.Count != header.Lines || lines.Count==0) throw new CountConflict();
        var codes=new Dictionary<long,SortedSet<string>>();
        if (!await r.NextResultAsync(ct)) throw new CountConflict();
        while(await r.ReadAsync(ct))
        {
            var key=r.GetInt64(0);
            if(!codes.TryGetValue(key,out var set)) codes[key]=set=new(StringComparer.Ordinal);
            set.Add(r.GetString(1));
        }
        for(int i=0;i<lines.Count;i++)
            if(codes.TryGetValue(lines[i].Id,out var set))
                lines[i]=lines[i] with {Code=set.Count==1?set.Min:null,Codes=set.ToArray()};
        var revision=Convert.ToHexString(SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(
            new { user, header, lines, versions, closed, prior })));
        await r.CloseAsync();
        List<BlindLine>? catalog=null;
        List<CountReference>? units=null,conditions=null;
        if(add && closed.Count<lines.Count)
        {
            cmd.Parameters.Clear();
            cmd.Parameters.AddWithValue("@sheet",header.Team!.SheetId);
            cmd.Parameters.AddWithValue("@warehouse",warehouse);
            (catalog,units,conditions)=await ManagerInventoryReader.ReferencesAsync(cmd,ct);
        }
        return new(header,lines,catalog,units,conditions,CanAdd:catalog!=null,Revision:revision,StageId:revision,CanSubmit:closed.Count<lines.Count,
            RequireComplete:true,Previous:prior,ReadOnlyLines:closed);
    }

    private static async Task<CountReceipt?> TeamReceipt(SqlConnection db,SqlTransaction? tx,Guid user,
        CountActor actor,long warehouse,long work,Guid id,CancellationToken ct)
    {
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        cmd.CommandText="""
            SELECT Revision,ReceivedUtc,PayloadHash,WorkID,WarehouseID,LeaderAccount,AccountID,Device
            FROM dbo.TeamCountReceipts WHERE SubmissionID=@id;
            SELECT ClientID,ItemID FROM dbo.TeamCountAddedItems WHERE SubmissionID=@id;
            """;
        cmd.Parameters.AddWithValue("@id",id);
        await using var r=await cmd.ExecuteReaderAsync(ct);
        if(!await r.ReadAsync(ct)) return null;
        if(r.GetInt64(3)!=work || r.GetInt64(4)!=warehouse || r.GetGuid(5)!=user ||
            r.GetString(6)!=actor.Employee.AccountId || r.GetString(7)!=actor.Installation) throw new CountDenied();
        var receipt=new CountReceipt(id,warehouse,work,r.GetString(0),r.GetString(0),
            DateTime.SpecifyKind(r.GetDateTime(1),DateTimeKind.Utc),new()) { Fingerprint=(byte[])r[2] };
        if(!await r.NextResultAsync(ct)) throw new CountConflict();
        while(await r.ReadAsync(ct)) receipt.AddedIds.Add(r.GetGuid(0),r.GetInt64(1));
        return receipt;
    }

    public async Task<CountReceipt> SubmitTeam(CountActor actor, CountSubmission data,int limit,CancellationToken ct)
    {
        var user=await Leader(actor,ct);
        if(!await Allowed(actor,data.WarehouseId,ct)) throw new CountDenied();
        if(data.Additions is {Length:>0} && !(await permissions.CountAdditionWarehousesAsync(actor.Employee,ct)).Contains(data.WarehouseId))
            throw new CountDenied();
        await using var db=await OpenAsync(ct);
        await using var tx=(SqlTransaction)await db.BeginTransactionAsync(IsolationLevel.Serializable,ct);
        var result=await WriteTeam(db,tx,user,actor,data,limit,ct);
        await tx.CommitAsync(ct);
        return result;
    }

    internal static async Task<CountReceipt> WriteTeam(SqlConnection db,SqlTransaction tx,Guid user,
        CountActor actor,CountSubmission data,int limit,CancellationToken ct)
    {
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        cmd.CommandText="DECLARE @rc int; EXEC @rc=sys.sp_getapplock @Resource=@key,@LockMode='Exclusive',@LockOwner='Transaction',@LockTimeout=5000; SELECT @rc";
        cmd.Parameters.AddWithValue("@key","FFP:Team:"+((data.SheetId-TeamBase)/2).ToString(CultureInfo.InvariantCulture));
        if((int)(await cmd.ExecuteScalarAsync(ct))! < 0) throw new TimeoutException();
        var prior=await TeamReceipt(db,tx,user,actor,data.WarehouseId,data.SheetId,data.SubmissionId,ct);
        if(prior!=null) return prior.Matches(data)?prior:throw new CountConflict();
        var add=data.Additions is { Length:>0 };
        var sheet=await ReadTeam(db,tx,user,data.WarehouseId,data.SheetId,add,ct);
        var values=TeamValues(sheet with { Header=sheet.Header with { DemoData=data.DemoData } },data,limit);
        cmd.Parameters.Clear();
        cmd.CommandType=CommandType.StoredProcedure;
        cmd.CommandText="dbo.AcceptTeamCount";
        cmd.Parameters.AddWithValue("@id",data.SubmissionId);
        cmd.Parameters.AddWithValue("@user",user);
        cmd.Parameters.AddWithValue("@work",data.SheetId);
        cmd.Parameters.AddWithValue("@warehouse",data.WarehouseId);
        cmd.Parameters.AddWithValue("@account",actor.Employee.AccountId);
        cmd.Parameters.AddWithValue("@device",actor.Installation);
        cmd.Parameters.AddWithValue("@revision",data.Revision);
        cmd.Parameters.AddWithValue("@captured",data.CreatedAt);
        cmd.Parameters.AddWithValue("@hash",Hash(data));
        cmd.Parameters.Add("@lines",SqlDbType.Xml).Value=new XElement("lines",values.Select(v =>
            new XElement("item",new XAttribute("id",v.LineId),new XAttribute("qty",v.Quantity))),
            data.Additions.Select(a=>new XElement("add",new XAttribute("client",a.ClientId),
                new XAttribute("ref",a.ReferenceId),new XAttribute("unit",a.UnitId),
                new XAttribute("condition",a.ConditionId),new XAttribute("qty",a.Quantity),
                a.Expiry==null?null:new XAttribute("expiry",a.Expiry)))).ToString();
        try { await cmd.ExecuteNonQueryAsync(ct); }
        catch(SqlException ex) when(ex.Number is 51001 or 2627 or 2601) { throw new CountConflict(); }
        var result=await TeamReceipt(db,tx,user,actor,data.WarehouseId,data.SheetId,data.SubmissionId,ct)
            ?? throw new CountConflict();
        return result;
    }

    public static CountValue[] TeamValues(BlindSheet sheet,CountSubmission data,int limit)
    {
        if(!sheet.CanSubmit || sheet.Previous==null || sheet.ReadOnlyLines==null || sheet.Header.Team==null || sheet.Revision==null ||
            CountValidation.Validate(sheet,new(sheet.Revision,sheet.CanAdd),data,limit)!=null) throw new CountConflict();
        var locked=sheet.ReadOnlyLines!.ToHashSet();
        foreach(var v in data.Values.Where(v=>locked.Contains(v.LineId)))
            if(!sheet.Previous!.TryGetValue(v.LineId,out var q) ||
               decimal.Parse(v.Quantity,CultureInfo.InvariantCulture)!=decimal.Parse(q,CultureInfo.InvariantCulture))
                throw new CountConflict();
        return data.Values.Where(v=>!locked.Contains(v.LineId)).ToArray();
    }
}
