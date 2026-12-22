using System.Globalization;
using System.Text.Json.Serialization;

namespace FFPMobile.FfpManagerBridge;

public record CountActor(WarehouseIdentity Employee,string Installation);
public record CountWindow(string Revision,bool CanAdd,
    [property: JsonIgnore] long? AcceptedSubmissions = null);

// Null means leave that column untouched. History belongs to the sheet, across all users.
public sealed record CountFields(decimal? FirstCount, decimal? SecondCount, decimal FinalCount);
public sealed record CountWrites(long ExpectedPriorSubmissions, Dictionary<long,CountFields> Existing,
    Dictionary<Guid,CountFields> Added)
{
    // Called after receipt lookup and validation. The writer must recheck this history
    // under the sheet lock before applying either dictionary.
    public static CountWrites Plan(CountSubmission snapshot, long prior)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(prior);
        CountFields Fields(string text)
        {
            if (!CountValidation.Quantity(text)) throw new ArgumentException("Invalid quantity");
            var value = decimal.Parse(text, CultureInfo.InvariantCulture);
            return prior == 0 ? new(value,null,value) : new(null,value,value);
        }
        return new(prior,snapshot.Values.ToDictionary(x=>x.LineId,x=>Fields(x.Quantity)),
            snapshot.Additions.ToDictionary(x=>x.ClientId,x=>Fields(x.Quantity)));
    }
}
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public record CountValue(long LineId,string Quantity);
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public record NewCountValue(Guid ClientId,long ReferenceId,string? Code,string Name,string? Description,
    long UnitId,long ConditionId,string? Expiry,string Quantity);
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public record CountSubmission(int Version,Guid SubmissionId,long WarehouseId,long SheetId,string StageId,
    string Revision,bool DemoData,DateTimeOffset CreatedAt,CountValue[] Values,NewCountValue[] Additions);
public record CountReceipt(Guid SubmissionId,long WarehouseId,long SheetId,string StageId,string Revision,
    DateTimeOffset ProcessedAt,Dictionary<Guid,long> AddedIds)
{
    [JsonIgnore] public byte[]? Fingerprint { get; init; }
    public bool Matches(CountSubmission data) => Fingerprint!=null &&
        Fingerprint.SequenceEqual(SqlCountProcessing.Hash(data));
}

// Implemented only by the authorized FFP Manager transaction boundary. The manager must
// recheck access and revision inside the transaction, and persist audit, rows and receipt
// atomically. No generic SQL update or fallback to inventory credentials is permitted.
public interface ICountProcessing
{
    Task<CountWindow?> WindowAsync(CountActor actor,BlindSheet sheet,CancellationToken ct);
    Task<CountReceipt?> ReceiptAsync(CountActor actor,long warehouse,long sheet,Guid id,CancellationToken ct);
    Task<CountReceipt> ProcessOnceAsync(CountActor actor,CountSubmission snapshot,CountWrites writes,CancellationToken ct);
}

public static class CountValidation
{
    public static bool Quantity(string? text) =>
        text is { Length: >0 and <=40 } && text.All(c => char.IsAsciiDigit(c) || c=='.') &&
        text[0]!='.' && text[^1]!='.' && (text.IndexOf('.') is -1 || text.Length-text.IndexOf('.')<=5) &&
        decimal.TryParse(text,NumberStyles.AllowDecimalPoint,CultureInfo.InvariantCulture,out var q) &&
        q <= 922337203685477.5807m;

    public static string? Validate(BlindSheet current,CountWindow window,CountSubmission data,int limit)
    {
        if (data.Version!=1 || data.SubmissionId==Guid.Empty || data.CreatedAt==default ||
            data.Values is null || data.Additions is null || data.Values.Length+data.Additions.Length is 0 ||
            data.Values.Length+data.Additions.Length>limit) return "invalid-count-payload";
        if (current.Header.Id!=data.SheetId || current.Header.WarehouseId!=data.WarehouseId ||
            current.Header.DemoData!=data.DemoData || string.IsNullOrWhiteSpace(window.Revision) ||
            data.StageId!=window.Revision ||
            window.Revision!=data.Revision) return "count-conflict";
        var ids = current.Items.Select(x=>x.Id).ToHashSet();
        foreach (var entry in data.Values)
            if (entry is null || !ids.Remove(entry.LineId) || !Quantity(entry.Quantity)) return "invalid-count-line";
        if (ids.Count!=0) return "count-incomplete";
        if (data.Additions.Length!=0 && !window.CanAdd) return "addition-denied";
        var clientIds = new HashSet<Guid>();
        var existing = current.Items.Select(i=>i.Identity()).ToHashSet();
        var references = (current.Catalogue ?? []).ToDictionary(x=>x.Id);
        foreach (var addition in data.Additions)
        {
            if (addition is null || addition.Name is {Length:>400} || addition.Description is {Length:>500} ||
                addition.Code is {Length:>100} || addition.ClientId==Guid.Empty || !clientIds.Add(addition.ClientId) ||
                !Quantity(addition.Quantity) || !references.TryGetValue(addition.ReferenceId,out var product) ||
                product.Code!=addition.Code || string.IsNullOrWhiteSpace(addition.Name) ||
                product.Name!=addition.Name || product.Description!=addition.Description ||
                current.Units?.Any(x=>x.Id==addition.UnitId)!=true ||
                current.Conditions?.Any(x=>x.Id==addition.ConditionId)!=true ||
                (addition.Expiry!=null && (!DateOnly.TryParseExact(addition.Expiry,"yyyy-MM-dd",
                    CultureInfo.InvariantCulture,DateTimeStyles.None,out var expires) || expires.Year<1753)))
                return "invalid-addition";
            if (!existing.Add(new(addition.Name,addition.Description ?? "",addition.UnitId,
                addition.ConditionId,addition.Expiry))) return "duplicate-count-line";
        }
        return null;
    }
}
