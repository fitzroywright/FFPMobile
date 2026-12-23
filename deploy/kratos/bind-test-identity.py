#!/usr/bin/python3
"""Link the initial administrator to a verified FFP XAF identity. No SQL writes."""
import json, os, pathlib, pwd, sqlite3, stat, subprocess, sys, tempfile, uuid

SQL = """
SET NOCOUNT ON;
IF DB_NAME() <> 'FFP' OR ISNULL(CONVERT(nvarchar(40),CONNECTIONPROPERTY('auth_scheme')),'') <> 'KERBEROS'
 THROW 50001, 'Expected FFP over Kerberos', 1;
SELECT CONVERT(varchar(36),u.Oid)
FROM PermissionPolicyUser u JOIN PermissionUsers p ON p.Oid=u.Oid
WHERE u.GCRecord IS NULL AND u.UserName=N'FWright' AND u.IsActive=1
AND EXISTS (SELECT 1 FROM PermissionPolicyUserUsers_PermissionPolicyRoleRoles l
JOIN PermissionPolicyRole r ON r.Oid=l.Roles WHERE l.Users=u.Oid AND r.GCRecord IS NULL AND r.IsAdministrative=1);
IF @@ROWCOUNT <> 1 THROW 50002, 'Expected one active FWright administrator', 1;
"""

def require(ok,message):
    if not ok:
        raise SystemExit(message)

def guid(value):
    result=uuid.UUID(value)
    require(result.int,"Empty identifier")
    return str(result)

def lookup(trust_test=False):
    with tempfile.TemporaryDirectory() as d:
        env={"PATH":"/usr/bin:/bin","KRB5CCNAME":"FILE:"+d+"/ticket","HOME":d}
        subprocess.run(["/usr/bin/kinit","-l","5m","FWright@FFTPJ.LOCAL"],env=env,check=True)
        try:
            value=subprocess.check_output(["/opt/mssql-tools18/bin/sqlcmd","-E","-Nm",*(["-C"] if trust_test else []),"-S",
                "tcp:jmdb01.fftpj.local,1433","-d","FFP","-K","ReadOnly","-b","-l","8","-t","10",
                "-h","-1","-W","-Q",SQL],env=env,text=True,timeout=25)
            return guid(value.strip())
        finally:
            subprocess.run(["/usr/bin/kdestroy"],env=env,check=False)

def configure(c,db,user):
    require(c["Kratos"]["Database"]=="FFP" and not c["StockCount"]["EnableProcessing"],"Expected read-only FFP")
    rows=db.execute("""SELECT a.account_id,i.scope_id,i.subject_id FROM common_security_accounts a
        JOIN common_security_identities i USING(application_id,account_id)
        WHERE a.application_id='ffp-mobile' AND a.login_name='FWright' AND a.population=3
        AND a.status=1 AND i.provider_id='active-directory'""").fetchall()
    require(len(rows)==1,"Expected one active FWright AD administrator")
    account,directory,subject=rows[0]
    require(account in c["Devices"]["AdministratorAccountIds"],"Device administrator mismatch")
    binding=dict(DirectoryId=guid(directory),SubjectId=guid(subject),UserId=guid(user))
    erp=c["FfpManager"]
    security=c["Security"]
    for app in ("warehouse","field-officers","security-post"):
        source=erp if app=="warehouse" else erp["Applications"][app]
        bindings=source["Bindings"]
        require(account not in bindings or bindings[account]==binding,"Conflicting account mapping")
        require(all(k==account or guid(v["UserId"])!=binding["UserId"] for k,v in bindings.items()),"XAF user already linked")
        bindings[account]=binding
        parent=security if app=="warehouse" else security.setdefault("Applications",{})
        ids=parent.setdefault("Warehouse" if app=="warehouse" else app,{}).setdefault("AdditionalAdministratorAccountIds",[])
        if account not in ids:
            ids.append(account)

def main():
    require(os.geteuid()==0 and sys.argv[1:] in (["--enable-FWright-test-login"],["--enable-FWright-test-login","--trust-ffp-test-once"]),"Explicit FFP test login authorization required")
    svc="aegis-ffpmobile-services"
    require(subprocess.run(["systemctl","is-active","--quiet",svc]).returncode==3,"Initial setup only")
    path=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
    st=path.lstat()
    require(stat.S_ISREG(st.st_mode) and st.st_uid==0 and st.st_gid==pwd.getpwnam(svc).pw_gid
            and not st.st_mode&0o027,"Unsafe configuration permissions")
    raw=path.read_bytes()
    c=json.loads(raw)
    require(c["Kratos"]["Database"]=="FFP" and not c["StockCount"]["EnableProcessing"],"Expected read-only FFP")
    user=lookup("--trust-ffp-test-once" in sys.argv)
    db=sqlite3.connect("file:/var/lib/"+svc+"/accounts.db?mode=ro",uri=True)
    db.execute("pragma trusted_schema=off")
    configure(c,db,user)
    db.close()
    require(path.read_bytes()==raw,"Settings changed. Retry.")
    os.umask(0o077)
    if c!=json.loads(raw):
        backup=path.with_name("appsettings.before-identity.json")
        with backup.open("xb") as f:
            f.write(raw)
            f.flush()
            os.fsync(f.fileno())
        with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
            f.write(json.dumps(c,indent=2).encode())
            f.flush()
            os.fchown(f.fileno(),0,st.st_gid)
            os.fchmod(f.fileno(),0o640)
            os.fsync(f.fileno())
        os.replace(f.name,path)
    print("FWright FFP identity linked. XAF service decisions still required.")

if __name__=="__main__":
    main()
