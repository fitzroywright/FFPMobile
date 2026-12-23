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
        c["StockCount:EnableProcessing"]="true";
        c["StockCount:FfpTeamOnly"]="true";
        c["StockCount:ConnectionSecret"]="ffpmobile-count-processor";
        Assert.True(KratosDeployment.TestAdministrators(c));
        c["StockCount:FfpTeamOnly"]="false";
        c["StockCount:EnableProcessing"]="false";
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

    [Theory]
    [InlineData("FFP",true)]
    [InlineData("FFP",false)]
    [InlineData("FFPJM",true)]
    [InlineData("FFPJM",false)]
    public void SameEncryptedSqlPolicyForBothRoles(string database,bool reader)
    {
        var source=$"Server=tcp:jmdb01.fftpj.local,1433;Database={database};Integrated Security=true;Encrypt=False;TrustServerCertificate=False";
        var sql=new Microsoft.Data.SqlClient.SqlConnectionStringBuilder(KratosDeployment.Connection(source,true,database,reader));
        Assert.True(sql.TrustServerCertificate);
        Assert.Equal(Microsoft.Data.SqlClient.SqlConnectionEncryptOption.Mandatory,sql.Encrypt);
        Assert.Equal(reader,sql.ApplicationIntent==Microsoft.Data.SqlClient.ApplicationIntent.ReadOnly);
    }

    [Fact]
    public void OnlyTrustedOperationalTargetIsAccepted()
    {
        const string connection="Server=tcp:jmdb01.fftpj.local,1433;Database=FFPJM;Integrated Security=true";
        var test=connection.Replace("FFPJM","FFP");
        Assert.Contains("Initial Catalog=FFP;",KratosDeployment.Connection(test,true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection,true,"FFP"));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,"FFPJM"));
        Assert.True(new Microsoft.Data.SqlClient.SqlConnectionStringBuilder(KratosDeployment.Connection(test+";TrustServerCertificate=true",true,"FFP")).TrustServerCertificate);
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,null));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(test,true,"OTHER"));
        Assert.Contains("Pooling=True",KratosDeployment.Connection(connection,true));
        Assert.True(new Microsoft.Data.SqlClient.SqlConnectionStringBuilder(KratosDeployment.Connection(connection+";TrustServerCertificate=true",true)).TrustServerCertificate);
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("FFPJM","FFP"),true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("jmdb01","other"),true));
    }
}
