using FFPMobile.Api;
using Xunit;

namespace FFPMobile.Tests;

public class KratosTests
{
    [Fact]
    public void OnlyTrustedOperationalTargetIsAccepted()
    {
        const string connection="Server=tcp:jmdb01.fftpj.local,1433;Database=FFPJM;Integrated Security=true";
        Assert.Contains("Pooling=True",KratosDeployment.Connection(connection,true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection+";TrustServerCertificate=true",true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("FFPJM","FFP"),true));
        Assert.Throws<InvalidOperationException>(()=>KratosDeployment.Connection(connection.Replace("jmdb01","other"),true));
    }
}
