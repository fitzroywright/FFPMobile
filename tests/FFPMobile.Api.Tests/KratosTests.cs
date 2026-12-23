using FFPMobile.Api;
using Microsoft.Extensions.Configuration;
using Xunit;

namespace FFPMobile.Tests;

public class KratosTests
{
    [Fact]
    public void TestEvaluationRequiresReadOnlyFfpWithoutAnExternalProvider()
    {
        var c=new ConfigurationManager();
        Assert.False(KratosDeployment.TestAdministrators(c));
        c["Kratos:Enabled"]="true";
        c["Kratos:Database"]="FFP";
        c["Kratos:FfpTestXafAdministrators"]="true";
        c["CommonSecrets:Providers:PrimarySecrets:Settings:BasePath"]="aegis/ffpmobile-test";
        Assert.True(KratosDeployment.TestAdministrators(c));
        foreach(var (key,value) in new[] { ("Kratos:Database","FFPJM"), ("Kratos:Enabled","false"),
            ("StockCount:EnableProcessing","true"), ("FfpManager:DemoData","true"),
            ("FfpManager:Applications:security-post:PermissionServiceOrigin","https://xaf.example"),
            ("CommonSecrets:Providers:PrimarySecrets:Settings:BasePath","aegis/ffpmobile") })
        {
            var saved=c[key];
            c[key]=value;
            Assert.Throws<InvalidOperationException>(()=>KratosDeployment.TestAdministrators(c));
            c[key]=saved;
        }
    }

    [Fact]
    public void CertificateExceptionIsExclusiveToTheNamedFfpReader()
    {
        const string source = "Server=tcp:jmdb01.fftpj.local,1433;Database=FFP;User ID=FFPMobile_FFP_Reader;Password=fixture;TrustServerCertificate=True;Encrypt=False";
        var sql = new Microsoft.Data.SqlClient.SqlConnectionStringBuilder(KratosDeployment.Connection(source,true,"FFP",true));
        Assert.True(sql.TrustServerCertificate);
        Assert.Equal(Microsoft.Data.SqlClient.SqlConnectionEncryptOption.Mandatory,sql.Encrypt);
        Assert.Equal(Microsoft.Data.SqlClient.ApplicationIntent.ReadOnly,sql.ApplicationIntent);
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(source,true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(source.Replace("Database=FFP","Database=FFPJM"),true,"FFPJM",true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(source.Replace("jmdb01","other"),true,"FFP",true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(source.Replace("FFPMobile_FFP_Reader","other"),true,"FFP",true));
    }

    [Fact]
    public void OnlyTrustedOperationalTargetIsAccepted()
    {
        const string connection="Server=tcp:jmdb01.fftpj.local,1433;Database=FFPJM;Integrated Security=true";
        var test=connection.Replace("FFPJM","FFP");
        Assert.Contains("Initial Catalog=FFP;",KratosDeployment.Connection(test,true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection,true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,"FFPJM"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test+";TrustServerCertificate=true",true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,null));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,"OTHER"));
        Assert.Contains("Pooling=True",KratosDeployment.Connection(connection,true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection+";TrustServerCertificate=true",true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("FFPJM","FFP"),true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("jmdb01","other"),true));
    }
}
