using Common.Security.Abstractions;
using Common.Security.Integration;
using Common.Security.Models;
using Microsoft.Data.Sqlite;


// Offline first-install utility. Never open an existing account store.
if (args.Length != 4 || string.IsNullOrWhiteSpace(args[1]) ||
    !Guid.TryParse(args[2], out var directory) || !Guid.TryParse(args[3], out var subject) ||
    directory == Guid.Empty || subject == Guid.Empty)
    throw new ArgumentException("Provide a new folder, verified AD login, directory GUID and subject GUID.");
var folder = Path.GetFullPath(args[0]);
if (Directory.Exists(folder)) throw new IOException("Choose a fresh output directory.");
Directory.CreateDirectory(folder);
var path = Path.Combine(folder, "accounts.db");
using (File.Open(path, FileMode.CreateNew)) { }
var connection = new SqliteConnectionStringBuilder { DataSource = path, Pooling = false };
var store = new RelationalAccountStore(() => new SqliteConnection(connection.ToString()), "ffp-mobile");
store.EnsureSchema();
var key = new ExternalIdentityKey("active-directory",directory.ToString("D"),subject.ToString("D"));
var account = store.Create(new AccountCreation(Guid.NewGuid().ToString("D"),args[1],args[1],
    AuthenticationProviderKind.ActiveDirectory,AccountPopulation.Administrator,SecurityAccountStatus.Active,key),
    "initial-device-admin:" + Environment.UserName);
if (store.List().Single().Id != account.Id || store.GetIdentities(account.Id).Single().Key != key)
    throw new InvalidOperationException("Initial device administrator verification failed.");

Console.WriteLine("Verified one AD-linked device administrator.");
