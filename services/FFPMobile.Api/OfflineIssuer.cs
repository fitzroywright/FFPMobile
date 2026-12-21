using System.Security.Cryptography;
using System.Text.Json;
using FFPMobile.Shared.WarehouseProtocol;

namespace FFPMobile.Api;

public static class OfflineIssuer
{
    public static OfflineProof? Issue(string? path, string application, string device, string account,
        IReadOnlyList<string> capabilities, DateTimeOffset deadline)
    {
        if (string.IsNullOrWhiteSpace(path) || capabilities.Count == 0) return null;
        var issuedAt = DateTimeOffset.UtcNow;
        if (deadline <= issuedAt || deadline > issuedAt.AddHours(8)) return null;
        using var key = RSA.Create();
        key.ImportFromPem(File.ReadAllText(path));
        if (key.KeySize < 2048) throw new InvalidOperationException("Invalid offline signing key size.");
        var document = JsonSerializer.SerializeToUtf8Bytes(new
        {
            application, device, account, capabilities, issuedAt, expiresAt = deadline
        });
        return new(document, key.SignData(document, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1));
    }
}
