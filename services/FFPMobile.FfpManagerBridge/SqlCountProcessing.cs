using System.Data;
using System.Globalization;
using System.Security.Cryptography;
using System.Text.Json;
using System.Xml.Linq;
using Microsoft.Data.SqlClient;

namespace FFPMobile.FfpManagerBridge;

public sealed class CountConflict : Exception;
public sealed class CountDenied : Exception;

public sealed partial class SqlCountProcessing(
    Func<CancellationToken,Task<string>> connection, IWarehousePermissionSource permissions,
    bool localTest = false, bool teamOnly = false) : ICountProcessing
{
    private async Task<SqlConnection> OpenAsync(CancellationToken ct)
    {
        var options = new SqlConnectionStringBuilder(await connection(ct)) {
            Encrypt = SqlConnectionEncryptOption.Mandatory,
            ConnectTimeout = 5, ApplicationName = "FFP count history", Pooling = !localTest
        };
        if (localTest) options.TrustServerCertificate = true;
        if (localTest && options.InitialCatalog != "FFP") throw new CountDenied();
        var db = new SqlConnection(options.ConnectionString);
        try
        {
            await db.OpenAsync(ct);
            using var cmd = db.CreateCommand();
            cmd.CommandText = (localTest ? "EXECUTE AS USER='MobileCountTest';" : "") + """
                SELECT CASE WHEN IS_MEMBER('MobileCountProcessor')=1 AND IS_MEMBER('db_owner')=0
                  AND IS_SRVROLEMEMBER('sysadmin')=0
                  AND NOT EXISTS (SELECT 1 FROM (VALUES ('dbo.Inventory'),('dbo.CountSheetItems'),
                    ('dbo.CountSheets'),('dbo.CountSheetSubmissions'),('dbo.CountSheetSubmissionItems')) s(obj)
                    WHERE ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','UPDATE'),1)<>0
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','INSERT'),1)<>0
                       OR ISNULL(HAS_PERMS_BY_NAME(obj,'OBJECT','DELETE'),1)<>0)
                THEN 1 ELSE 0 END
                """;
            if (!Equals(await cmd.ExecuteScalarAsync(ct),1)) throw new CountDenied();
            return db;
        }
        catch { await db.DisposeAsync(); throw; }
    }

    public async Task<bool> ReadyAsync(CancellationToken ct)
    {
        await using var db=await OpenAsync(ct);
        using var cmd=db.CreateCommand();
        cmd.CommandText=teamOnly ? """
            SELECT CASE WHEN HAS_PERMS_BY_NAME('dbo.AcceptTeamCount','OBJECT','EXECUTE')=1
                AND HAS_PERMS_BY_NAME('dbo.MobileTeamWork','OBJECT','SELECT')=1
                AND HAS_PERMS_BY_NAME('dbo.MobileTeamLines','OBJECT','SELECT')=1
                AND HAS_PERMS_BY_NAME('dbo.TeamCountReceipts','OBJECT','SELECT')=1
                AND HAS_PERMS_BY_NAME('dbo.AcceptMobileCount','OBJECT','EXECUTE')=0
                AND HAS_PERMS_BY_NAME('dbo.ReturnMobileCount','OBJECT','EXECUTE')=0
                THEN 1 ELSE 0 END
            """ : """
            SELECT CASE WHEN HAS_PERMS_BY_NAME('dbo.AcceptMobileCount','OBJECT','EXECUTE')=1
                AND HAS_PERMS_BY_NAME('dbo.ReturnMobileCount','OBJECT','EXECUTE')=1
                AND HAS_PERMS_BY_NAME('dbo.MobileCountStatus','OBJECT','SELECT')=1
                AND HAS_PERMS_BY_NAME('dbo.CountSheetSubmissions','OBJECT','SELECT')=1
                AND HAS_PERMS_BY_NAME('dbo.CountSheetSubmissionItems','OBJECT','SELECT')=1
                THEN 1 ELSE 0 END
            """;
        return Equals(await cmd.ExecuteScalarAsync(ct),1);
    }

    private async Task<bool> Allowed(CountActor actor,long warehouse,CancellationToken ct) =>
        (await permissions.CountSubmissionWarehousesAsync(actor.Employee,ct)).Contains(warehouse);

    public async Task<CountWindow?> WindowAsync(CountActor actor,BlindSheet sheet,CancellationToken ct)
    {
        if (teamOnly || sheet.Revision is null || !await Allowed(actor,sheet.Header.WarehouseId,ct)) return null;
        var state=(await StatesAsync([sheet.Header.WarehouseId],sheet.Header.Id,sheet.Header.DemoData,ct)).SingleOrDefault();
        if (state is null || state.Locked || state.Posted) throw new CountConflict();
        return new(state.Revision(sheet.Revision),(await permissions.CountAdditionWarehousesAsync(actor.Employee,ct))
            .Contains(sheet.Header.WarehouseId),state.Sequence);
    }

    public async Task<CountReceipt?> ReceiptAsync(CountActor actor,long warehouse,long sheet,Guid id,CancellationToken ct)
    {
        if (!await Allowed(actor,warehouse,ct)) throw new CountDenied();
        await using var db = await OpenAsync(ct);
        if(sheet>=TeamBase) return await TeamReceipt(db,null,await Leader(actor,ct),actor,warehouse,sheet,id,ct);
        return await Find(db,null,actor,warehouse,sheet,id,ct);
    }

    private static async Task<CountReceipt?> Find(SqlConnection db,SqlTransaction? tx,CountActor actor,
        long warehouse,long sheet,Guid id,CancellationToken ct)
    {
        using var cmd = db.CreateCommand();
        cmd.Transaction=tx;
        cmd.CommandText = """
            SELECT s.WarehouseID,s.CountSheetID,s.SubmittedBy,s.DeviceID,s.Revision,s.SubmittedDate,
                   s.PayloadHash,i.ClientID,i.CountSheetItemID
            FROM dbo.CountSheetSubmissions s LEFT JOIN dbo.CountSheetSubmissionItems i
              ON i.SubmissionID=s.ID AND i.ClientID IS NOT NULL WHERE s.ID=@id
            """;
        cmd.Parameters.Add("@id",SqlDbType.UniqueIdentifier).Value=id;
        await using var rows=await cmd.ExecuteReaderAsync(ct);
        if (!await rows.ReadAsync(ct)) return null;
        if (rows.GetInt64(0)!=warehouse || rows.GetInt64(1)!=sheet ||
            rows.GetString(2)!=actor.Employee.AccountId || rows.GetString(3)!=actor.Installation) throw new CountConflict();
        var revision=rows.GetString(4);
        var receipt=new CountReceipt(id,warehouse,sheet,revision,revision,
            DateTime.SpecifyKind(rows.GetDateTime(5),DateTimeKind.Utc),[]) { Fingerprint=(byte[])rows[6] };
        do { if (!rows.IsDBNull(7)) receipt.AddedIds.Add(rows.GetGuid(7),rows.GetInt64(8)); }
        while (await rows.ReadAsync(ct));
        return receipt;
    }

    public static byte[] Hash(CountSubmission data) => SHA256.HashData(JsonSerializer.SerializeToUtf8Bytes(data));

    public async Task<CountReceipt> ProcessOnceAsync(CountActor actor,CountSubmission data,
        CountWrites writes,CancellationToken ct)
    {
        if (teamOnly || !await Allowed(actor,data.WarehouseId,ct)) throw new CountDenied();
        var canAdd=(await permissions.CountAdditionWarehousesAsync(actor.Employee,ct)).Contains(data.WarehouseId);
        await using var db=await OpenAsync(ct);
        await using var tx=(SqlTransaction)await db.BeginTransactionAsync(IsolationLevel.Serializable,ct);
        using var cmd=db.CreateCommand();
        cmd.Transaction=tx;
        cmd.CommandText="""
            DECLARE @result int;
            EXEC @result=sys.sp_getapplock @Resource=@lock,@LockMode='Exclusive',
                @LockOwner='Transaction',@LockTimeout=5000;
            SELECT @result;
            """;
        cmd.Parameters.AddWithValue("@lock","FFP:CountSheet:"+data.SheetId.ToString(CultureInfo.InvariantCulture));
        if ((int)(await cmd.ExecuteScalarAsync(ct))!<0) throw new TimeoutException();
        var prior=await Find(db,tx,actor,data.WarehouseId,data.SheetId,data.SubmissionId,ct);
        if (prior!=null)
        {
            if (!prior.Matches(data)) throw new CountConflict();
            await tx.CommitAsync(ct);
            return prior;
        }
        var current=await ManagerInventoryReader.ReadLockedAsync(db,tx,data.WarehouseId,data.SheetId,ct)
            ?? throw new CountConflict();
        current=current with { Header=current.Header with { DemoData=data.DemoData } };
        var state=(await States(db,tx,[data.WarehouseId],data.SheetId,data.DemoData,ct)).SingleOrDefault();
        if (state is null || state.Posted || state.Locked || state.Sequence!=writes.ExpectedPriorSubmissions)
            throw new CountConflict();
        if (current.Revision==null || CountValidation.Validate(current,
            new(state.Revision(current.Revision),canAdd,state.Sequence),data,50000)!=null) throw new CountConflict();

        var xml=new XElement("sheet",
            data.Values.Select(x=>new XElement("item",new XAttribute("id",x.LineId),
                new XAttribute("q",writes.Existing[x.LineId].FinalCount))),
            data.Additions.Select(x=>new XElement("added",new XAttribute("client",x.ClientId),
                new XAttribute("q",writes.Added[x.ClientId].FinalCount),
                new XAttribute("unit",x.UnitId),new XAttribute("condition",x.ConditionId),
                new XAttribute("name",x.Name),x.Description==null?null:new XAttribute("description",x.Description),
                x.Code==null?null:new XAttribute("code",x.Code),x.Expiry==null?null:new XAttribute("expiry",x.Expiry))));
        cmd.Parameters.Clear();
        cmd.CommandType=CommandType.StoredProcedure;
        cmd.CommandText="dbo.AcceptMobileCount";
        cmd.Parameters.AddWithValue("@id",data.SubmissionId);
        cmd.Parameters.AddWithValue("@sheet",data.SheetId);
        cmd.Parameters.AddWithValue("@warehouse",data.WarehouseId);
        cmd.Parameters.AddWithValue("@prior",writes.ExpectedPriorSubmissions);
        cmd.Parameters.AddWithValue("@actor",actor.Employee.AccountId);
        cmd.Parameters.AddWithValue("@device",actor.Installation);
        cmd.Parameters.AddWithValue("@revision",data.Revision);
        cmd.Parameters.AddWithValue("@hash",Hash(data));
        cmd.Parameters.AddWithValue("@captured",data.CreatedAt);
        cmd.Parameters.AddWithValue("@demo",data.DemoData);
        cmd.Parameters.Add("@lines",SqlDbType.Xml).Value=xml.ToString(SaveOptions.DisableFormatting);
        try { await cmd.ExecuteNonQueryAsync(ct); }
        catch(SqlException ex) when (ex.Number is 51001 or 2627 or 2601) { throw new CountConflict(); }
        var accepted=await Find(db,tx,actor,data.WarehouseId,data.SheetId,data.SubmissionId,ct)
            ?? throw new CountConflict();
        await tx.CommitAsync(ct);
        return accepted;
    }
}
