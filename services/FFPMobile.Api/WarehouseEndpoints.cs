using System.Net.Http.Headers;
using System.Text;
using Common.Diagnostics;
using Common.Security.Abstractions;
using Common.Security.Plugin.ActiveDirectory;
using FFPMobile.FfpManagerBridge;
using FFPMobile.Shared.WarehouseProtocol;

namespace FFPMobile.Api;

public static partial class WarehouseEndpoints
{
    public static void MapWarehouseEndpoints(this WebApplication app)
    {
        MapInventory(app);
        var log = app.Services.GetRequiredService<ILoggerFactory>().CreateLogger("FFPMobile.Security");
        var administrators = (app.Configuration.GetSection("Devices:AdministratorAccountIds").Get<string[]>() ?? [])
            .ToHashSet(StringComparer.Ordinal);
        IReadOnlySet<string> AdditionalAccounts(string section) =>
            (app.Configuration.GetSection($"Security:{section}:AdditionalAdministratorAccountIds")
                .Get<string[]>() ?? []).ToHashSet(StringComparer.Ordinal);
        var additionalStaffAccounts = new Dictionary<string, IReadOnlySet<string>>(StringComparer.Ordinal)
        {
            [Protocol.Application] = AdditionalAccounts("Warehouse"),
            [Protocol.FieldOfficers] = AdditionalAccounts($"Applications:{Protocol.FieldOfficers}"),
            [Protocol.SecurityPost] = AdditionalAccounts($"Applications:{Protocol.SecurityPost}")
        };
        app.MapGet("/health/bridge", async (IWarehousePermissionSource source, CancellationToken ct) =>
            Results.Ok(new { available = await source.IsReadyAsync(ct) })).RequireRateLimiting("sessions");
        app.MapGet("/health", () => Results.Ok(new { status = "alive" }));
        app.MapGet("/health/ready", async (IAccountStore accounts, DeviceStore devices, IEnumerable<IDependencyDiagnosticProbe> probes,
            IWarehousePermissionSource permissions, CancellationToken ct) =>
        {
            _ = accounts.Find("ffpmobile-readiness-probe");
            _ = devices.Find("ffpmobile-readiness-probe");
            using var timeout=CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(14));
            ct=timeout.Token;
            var directory = probes.OfType<ActiveDirectoryDependencyProbe>().SingleOrDefault();
            bool ready = directory is not null && (await directory.VerifyAsync(ct)).Passed && await permissions.IsReadyAsync(ct) && await InventoryReady(app, ct) && await KratosDeployment.Dependencies(app,ct);
            return Results.Json(new { status = ready ? "ready" : "unavailable" }, statusCode: ready ? 200 : 503);
        });

        app.MapPost("/api/devices/register", (RegisterDevice input, HttpRequest request, InstallationProof proof, DeviceStore devices) =>
        {
            if (!Protocol.SupportsApplication(input.Application) || string.IsNullOrWhiteSpace(input.Name) || input.Name.Length > 80 ||
                input.Name.Any(char.IsControl) || input.PublicKey is null || input.PublicKey.Length > 180)
                return Error(400, "invalid-registration");

            byte[] key;
            try { key = Convert.FromBase64String(input.PublicKey); }
            catch (FormatException) { return Error(400, "invalid-registration"); }

            string id = Protocol.InstallationId(key);
            if (!proof.Verify(request, id, key, "")) return Error(401, "installation-proof-required");
            var device = devices.Register(id, input.Name.Trim(), input.Application, key).Details;
            return device.Application == input.Application ? Results.Ok(device) : Error(403, "application-mismatch");
        }).RequireRateLimiting("devices");

        app.MapGet("/api/devices/status", (HttpRequest request, InstallationProof proof) =>
            proof.Authenticate(request) is { } device ? Results.Ok(device.Details) : Error(401, "installation-proof-required"))
            .RequireRateLimiting("devices");

        app.MapPost("/api/auth/login", async (SessionLogin input, HttpRequest request, InstallationProof proof,
            EmployeeAuthentication authentication, IWarehousePermissionSource permissions, MobileSessions sessions,
            DeviceStore devices, CancellationToken ct) =>
        {
            if (!Protocol.SupportsApplication(input.Application)) return Error(403, "application-not-enabled");
            var device = proof.Authenticate(request);
            if (device is null) return Error(401, "installation-proof-required");
            if (device.Details.Application != input.Application) return Error(403, "application-mismatch");
            if (device.Details.Status != DeviceStatus.Approved) return DeviceDenied(device.Details.Status);

            var source = PermissionSource(request, permissions, input.Application);
            var employee = source is null
                ? authentication.Authenticate(input.UserName,input.Password,AccountPopulation.Staff,additionalStaffAccounts[input.Application])
                : await authentication.StaffAsync(input.UserName,input.Password,additionalStaffAccounts[input.Application],source,ct);
            if (employee is null)
            {
                log.LogWarning("{Application} login rejected for installation {DeviceId}", input.Application, device.Details.Id);
                return Error(401, "employee-not-authorized");
            }
            if (source is null) return PermissionsDenied(input.Application);
            var modules = await source.ResolveAsync(employee.Identity, ct);
            if (modules.Count == 0)
            {
                log.LogWarning("Permissions unavailable for {Application} account {AccountId} on {DeviceId}",
                    input.Application, employee.Account.Id, device.Details.Id);
                return PermissionsDenied(input.Application);
            }
            if (!devices.RecordConnection(device.Details.Id, device.Version)) return Error(403, "device-approval-changed");

            var session = sessions.Create(employee, device);
            log.LogInformation("{Application} session started for {AccountId} on {DeviceId}", input.Application, employee.Account.Id, device.Details.Id);
            return Results.Ok(new EmployeeSession(session.Token, employee.Account.DisplayName, session.ExpiresAt, modules,
                session.AccountId, OfflineIssuer.Issue(app.Configuration["Offline:PrivateKeyPath"],
                    input.Application, device.Details.Id, session.AccountId, modules, session.Identity.Deadline)));
        }).RequireRateLimiting("credentials");

        var authenticated = app.MapGroup("/api/auth").RequireRateLimiting("sessions");
        authenticated.MapGet("/me", async (HttpRequest request, InstallationProof proof, MobileSessions sessions,
            IAccountStore accounts, DeviceStore devices, IWarehousePermissionSource permissions, CancellationToken ct) =>
        {
            var context = await AuthorizeAsync(request, proof, sessions, devices, permissions, ct);
            if (context.Error is not null) return context.Error;
            var session = context.Session!;
            var account = accounts.Find(session.AccountId);
            return account is null ? Error(401, "session-expired") :
                Results.Ok(new EmployeeSession(session.Token, account.DisplayName, session.ExpiresAt, context.Modules!, account.Id));
        });
        authenticated.MapGet("/permissions", async (HttpRequest request, InstallationProof proof, MobileSessions sessions,
            DeviceStore devices, IWarehousePermissionSource permissions, CancellationToken ct) =>
        {
            var context = await AuthorizeAsync(request, proof, sessions, devices, permissions, ct);
            return context.Error ?? Results.Ok(new { authorizedModules = context.Modules });
        });
        authenticated.MapPost("/refresh", async (HttpRequest request, InstallationProof proof, MobileSessions sessions,
            IAccountStore accounts, DeviceStore devices, IWarehousePermissionSource permissions, CancellationToken ct) =>
        {
            var context = await AuthorizeAsync(request, proof, sessions, devices, permissions, ct);
            if (context.Error is not null) return context.Error;
            var next = sessions.Refresh(context.Session!.Token, context.Device!);
            var account = next is null ? null : accounts.Find(next.AccountId);
            return next is null || account is null ? Error(401, "session-expired") :
                Results.Ok(new EmployeeSession(next.Token, account.DisplayName, next.ExpiresAt, context.Modules!, account.Id));
        });
        authenticated.MapPost("/logout", (HttpRequest request, InstallationProof proof, MobileSessions sessions) =>
        {
            string token = Bearer(request);
            if (token.Length == 0 || proof.Authenticate(request, token) is not { } device)
                return Error(401, "installation-proof-required");
            var existing = sessions.Find(token, device);
            sessions.Remove(token, device);
            if (existing is not null)
                log.LogInformation("{Application} session ended for {AccountId} on {DeviceId}", device.Details.Application, existing.AccountId, device.Details.Id);
            return Results.NoContent();
        });

        var admin = app.MapGroup("/api/admin/devices").RequireRateLimiting("credentials");
        admin.MapGet("", (HttpRequest request, EmployeeAuthentication authentication, DeviceStore devices, string? after) =>
        {
            var actor = Admin(request, authentication, administrators);
            if (actor is null)
            {
                log.LogWarning("Unauthorized device inventory request");
                return Error(403, "device-administration-denied");
            }
            if (after is not null && !InstallationProof.IsDeviceId(after)) return Error(400, "invalid-cursor");
            log.LogInformation("Device inventory viewed by {AccountId}", actor);
            return Results.Ok(devices.List(after ?? ""));
        });
        admin.MapPut("/{id}/status/{status}", (string id, string status, HttpRequest request,
            EmployeeAuthentication authentication, DeviceStore devices) =>
        {
            var actor = Admin(request, authentication, administrators);
            if (actor is null)
            {
                log.LogWarning("Unauthorized device approval request");
                return Error(403, "device-administration-denied");
            }
            if (!InstallationProof.IsDeviceId(id) ||
                !Enum.TryParse<DeviceStatus>(status, true, out var next) ||
                next is not (DeviceStatus.Approved or DeviceStatus.Suspended or DeviceStatus.Revoked) ||
                !string.Equals(next.ToString(), status, StringComparison.OrdinalIgnoreCase))
                return Error(400, "invalid-device-status");
            if (!devices.ChangeStatus(id, next, actor)) return Error(409, "device-status-unchanged");
            log.LogInformation("Installation {DeviceId} changed to {Status} by {AccountId}", id, next, actor);
            return Results.NoContent();
        });
    }

    private sealed record Authorization(IResult? Error, RegisteredDevice? Device = null,
        Common.Security.Services.OpaqueAccountSession<DeviceSession>? Session = null, IReadOnlyList<string>? Modules = null);

    private static async Task<Authorization> AuthorizeAsync(HttpRequest request, InstallationProof proof, MobileSessions sessions,
        DeviceStore devices, IWarehousePermissionSource permissions, CancellationToken ct)
    {
        string token = Bearer(request);
        if (token.Length == 0) return new(Error(401, "session-expired"));
        var device = proof.Authenticate(request, token);
        if (device is null) return new(Error(401, "installation-proof-required"));
        if (device.Details.Status != DeviceStatus.Approved) return new(DeviceDenied(device.Details.Status));
        var session = sessions.Find(token, device);
        if (session is null) return new(Error(401, "session-expired"));
        var source = PermissionSource(request, permissions, device.Details.Application);
        IReadOnlyList<string> modules = source is null ? [] : await source.ResolveAsync(session.Identity.Employee, ct);
        if (modules.Count == 0) return new(PermissionsDenied(device.Details.Application));
        if (sessions.Find(token, device) is null) return new(Error(401, "session-expired"));
        if (!devices.RecordConnection(device.Details.Id, device.Version)) return new(Error(403, "device-approval-changed"));
        return new(null, device, session, modules);
    }

    private static IWarehousePermissionSource? PermissionSource(HttpRequest request,
        IWarehousePermissionSource warehouse, string application) =>
        application == Protocol.Application ? warehouse :
            request.HttpContext.RequestServices.GetKeyedService<IWarehousePermissionSource>(application);

    private static IResult PermissionsDenied(string application) =>
        Error(403, application == Protocol.Application ? "warehouse-access-denied" : "application-permissions-unavailable");

    private static string? Admin(HttpRequest request, EmployeeAuthentication authentication, HashSet<string> allowed)
    {
        if (!AuthenticationHeaderValue.TryParse(request.Headers.Authorization, out var header) ||
            !header.Scheme.Equals("Basic", StringComparison.OrdinalIgnoreCase) ||
            header.Parameter is not { Length: > 0 and <= 4096 } encoded)
            return null;
        string value;
        try { value = Encoding.UTF8.GetString(Convert.FromBase64String(encoded)); }
        catch (FormatException) { return null; }
        int split = value.IndexOf(':');
        if (split < 1 || allowed.Count == 0) return null;
        var actor = authentication.Authenticate(value[..split], value[(split + 1)..], AccountPopulation.Administrator);
        return actor is not null && allowed.Contains(actor.Account.Id) ? actor.Account.Id : null;
    }

    private static string Bearer(HttpRequest request) =>
        AuthenticationHeaderValue.TryParse(request.Headers.Authorization, out var header) &&
        header.Scheme.Equals("Bearer", StringComparison.OrdinalIgnoreCase) &&
        header.Parameter is { Length: 64 } token && token.All(Uri.IsHexDigit) ? token : "";

    private static IResult DeviceDenied(DeviceStatus status) => Error(403, status switch
    {
        DeviceStatus.PendingApproval => "device-pending",
        DeviceStatus.Suspended => "device-suspended",
        DeviceStatus.Revoked => "device-revoked",
        _ => "device-not-approved"
    });

    private static IResult Error(int status, string code) => Results.Json(new ApiError(code), statusCode: status);
}
