using System.Reflection;
using FFPMobile.FfpManagerBridge;
using FFPMobile.Shared.WarehouseProtocol;
using Microsoft.Data.SqlClient;

namespace FFPMobile.Api;

public static class KratosDeployment
{
    public static string Connection(string value,bool enforce,string? target="FFPJM",bool inventoryReader=false)
    {
        if (!enforce) return value;
        var sql=new SqlConnectionStringBuilder(value);
        var host=sql.DataSource;
        if (host.StartsWith("tcp:",StringComparison.OrdinalIgnoreCase)) host=host[4..];
        if (host.EndsWith(",1433",StringComparison.Ordinal)) host=host[..^5];
        // Only the dedicated FFP test reader may opt into the temporary SQL certificate exception.
        var testReader = inventoryReader && target == "FFP" && !sql.IntegratedSecurity &&
            sql.UserID == "FFPMobile_FFP_Reader" && sql.Password.Length > 0;
        if (target is not ("FFP" or "FFPJM") || !string.Equals(host,"jmdb01.fftpj.local",StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(sql.InitialCatalog,target,StringComparison.OrdinalIgnoreCase) ||
            (sql.TrustServerCertificate && !testReader) || sql.AttachDBFilename.Length!=0 || sql.FailoverPartner.Length!=0 ||
            !string.IsNullOrEmpty(sql.HostNameInCertificate))
            throw new InvalidOperationException("Invalid Kratos database target or certificate policy.");
        if (testReader) sql.ApplicationIntent=ApplicationIntent.ReadOnly;
        sql.Pooling=true;
        sql.MaxPoolSize=40;
        sql.ConnectTimeout=5;
        sql.Encrypt=SqlConnectionEncryptOption.Mandatory;
        sql.PersistSecurityInfo=false;
        return sql.ConnectionString;
    }

    public static bool TestAdministrators(IConfiguration config)
    {
        if (!config.GetValue<bool>("Kratos:FfpTestXafAdministrators")) return false;
        if (!config.GetValue<bool>("Kratos:Enabled") || config["Kratos:Database"] != "FFP" ||
            config.GetValue<bool>("StockCount:EnableProcessing") || config.GetValue<bool>("FfpManager:DemoData") ||
            config["CommonSecrets:Providers:PrimarySecrets:Settings:BasePath"] != "aegis/ffpmobile-test" ||
            config.GetSection("FfpManager").AsEnumerable().Any(p =>
                p.Key.EndsWith(":PermissionServiceOrigin",StringComparison.OrdinalIgnoreCase) &&
                !string.IsNullOrWhiteSpace(p.Value)))
            throw new InvalidOperationException("Built-in XAF test access requires isolated read-only FFP without an external evaluator.");
        return true;
    }

    public static void Configure(WebApplication app)
    {
        var config=app.Configuration;
        if (!config.GetValue<bool>("Kratos:Enabled")) return;
        if (config["Kratos:Database"] is not ("FFP" or "FFPJM"))
            throw new InvalidOperationException("Explicit Kratos database required.");
        if (!app.Environment.IsProduction() || !config.GetValue<bool>("Ingress:TrustLoopbackProxy") ||
            config.GetValue<bool>("FfpManager:DemoData") || config.GetValue<bool>("Development:UseFfpCountTestUser") ||
            config.GetValue<bool>("Development:TrustInventorySqlCertificate"))
            throw new InvalidOperationException("Kratos requires production configuration and trusted TLS.");
        var started=System.Diagnostics.Stopwatch.StartNew();
        var release=string.Empty;
        var marker=Path.Combine(AppContext.BaseDirectory,"release-id");
        if (File.Exists(marker)) release=File.ReadAllText(marker).Trim();
        if (!Guid.TryParseExact(release,"N",out _)) throw new InvalidOperationException("Release ID missing");
        var version=typeof(KratosDeployment).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        app.MapGet("/health/version",()=>Results.Ok(new {version,release,uptimeSeconds=(long)started.Elapsed.TotalSeconds}));
        app.Use(async (http,next)=>{
            var start=System.Diagnostics.Stopwatch.GetTimestamp();
            try { await next(http); }
            finally {
                var status=http.Response.StatusCode;
                if (status>=400)
                    app.Logger.LogWarning("Request failed {Route} {Status} {Trace} {ElapsedMs}",
                        (http.GetEndpoint() as RouteEndpoint)?.RoutePattern.RawText,status,http.TraceIdentifier,
                        (long)System.Diagnostics.Stopwatch.GetElapsedTime(start).TotalMilliseconds);
            }
        });
    }

    public static async Task<bool> Dependencies(WebApplication app,CancellationToken token)
    {
        if (!app.Configuration.GetValue<bool>("Kratos:Enabled")) return true;
        foreach(var key in new[]{Protocol.FieldOfficers,Protocol.SecurityPost})
            if (!await app.Services.GetRequiredKeyedService<IWarehousePermissionSource>(key).IsReadyAsync(token)) return false;
        return !app.Configuration.GetValue<bool>("StockCount:EnableProcessing") ||
            app.Services.GetService<ICountProcessing>() is SqlCountProcessing processor && await processor.ReadyAsync(token);
    }
}
