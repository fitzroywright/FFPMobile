using System.Security.Cryptography;
using System.Text.Json;
using FFPMobile.Api;
using Xunit;

public class OfflineIssuerTests
{
    [Fact]
    public void SignsOnlyBoundTimeLimitedPermissions()
    {
        var deadline = DateTimeOffset.UtcNow.AddHours(8);
        Assert.Null(OfflineIssuer.Issue(null, "app", "device", "employee", ["read"], deadline));
        Assert.Null(OfflineIssuer.Issue("unused", "app", "device", "employee", [], deadline));
        Assert.Null(OfflineIssuer.Issue("unused", "app", "device", "employee", ["read"], deadline.AddHours(1)));
        using var key = RSA.Create(2048);
        var path = Path.GetTempFileName();
        try
        {
            File.WriteAllText(path, key.ExportPkcs8PrivateKeyPem());
            var proof = OfflineIssuer.Issue(path, "app", "device", "employee", ["read"], deadline)!;
            Assert.True(key.VerifyData(proof.Document, proof.Signature, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1));
            using var claims = JsonDocument.Parse(proof.Document);
            var grant = claims.RootElement;
            Assert.Equal("app", grant.GetProperty("application").GetString());
            Assert.Equal("employee", grant.GetProperty("account").GetString());
            Assert.Equal("device", grant.GetProperty("device").GetString());
            Assert.Equal("read", grant.GetProperty("capabilities")[0].GetString());
            Assert.Equal(deadline, grant.GetProperty("expiresAt").GetDateTimeOffset());
        }
        finally { File.Delete(path); }
    }
}
