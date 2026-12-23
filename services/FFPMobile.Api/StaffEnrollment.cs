using Common.Security.Abstractions;
using Common.Security.Models;
using FFPMobile.FfpManagerBridge;
using Microsoft.Data.Sqlite;

namespace FFPMobile.Api;

public sealed class StaffEnrollment(string connection,string database,IReadOnlySet<string> configured,
    Func<string,CancellationToken,Task<Guid?>> lookup)
{
    public bool IsConfigured(string accountId) => configured.Contains(accountId);

    public async Task<BoundEmployee?> ResolveAsync(VerifiedIdentity identity,IAccountStore accounts,
        IWarehousePermissionSource permissions,CancellationToken ct)
    {
        var user=await lookup(identity.LoginName,ct);
        if (user is null || user==Guid.Empty) return null;
        var candidate=new WarehouseIdentity("",Guid.Parse(identity.Key.ScopeId),Guid.Parse(identity.Key.SubjectId))
            { EmployeeUserId=user };
        if ((await permissions.ResolveAsync(candidate,ct)).Count==0) return null;
        ct.ThrowIfCancellationRequested();
        AccountResolution result;
        try
        {
            // Common.Security rejects revoked identities and login collisions.
            result=accounts.Resolve(identity,AccountPopulation.Staff,true);
        }
        catch (InvalidOperationException) { return null; }
        var account=result.Account;
        if (account.Population!=AccountPopulation.Staff || IsConfigured(account.Id) ||
            !identity.LoginName.Equals(account.LoginName,StringComparison.OrdinalIgnoreCase) ||
            account.Status!=(result.Created ? SecurityAccountStatus.PendingAccess : SecurityAccountStatus.Active))
            return null;
        var employee=candidate with { AccountId=account.Id };
        if (!Pin(employee)) return null;
        if (result.Created)
        {
            accounts.SetStatus(account.Id,SecurityAccountStatus.Active,"provider:active-directory:xaf");
            account=accounts.Find(account.Id);
        }
        return account is { Status:SecurityAccountStatus.Active } ? new(account,employee) : null;
    }

    private bool Pin(WarehouseIdentity employee)
    {
        using var db=new SqliteConnection(connection);
        db.Open();
        using var cmd=db.CreateCommand();
        cmd.CommandText="""
            CREATE TABLE IF NOT EXISTS mobile_employee_links (
                environment TEXT NOT NULL, account TEXT NOT NULL, directory TEXT NOT NULL,
                subject TEXT NOT NULL, manager_user TEXT NOT NULL,
                PRIMARY KEY(environment,account), UNIQUE(environment,directory,subject),
                UNIQUE(environment,manager_user));
            INSERT INTO mobile_employee_links VALUES ($env,$account,$domain,$subject,$user)
                ON CONFLICT DO NOTHING;
            SELECT 1 FROM mobile_employee_links WHERE environment=$env AND account=$account
                AND directory=$domain AND subject=$subject AND manager_user=$user;
            """;
        cmd.Parameters.AddWithValue("$env",database);
        cmd.Parameters.AddWithValue("$account",employee.AccountId);
        cmd.Parameters.AddWithValue("$domain",employee.DirectoryId.ToString("D"));
        cmd.Parameters.AddWithValue("$subject",employee.SubjectId.ToString("D"));
        cmd.Parameters.AddWithValue("$user",employee.EmployeeUserId!.Value.ToString("D"));
        return cmd.ExecuteScalar() is 1L;
    }
}
