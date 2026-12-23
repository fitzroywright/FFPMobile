#!/usr/bin/python3
"""Repair a byte-swapped AD domain identifier for a single FFP test administrator."""
import datetime, json, os, pathlib, pwd, sqlite3, stat, subprocess, sys, tempfile, uuid

def require(ok,message):
    if not ok:
        raise SystemExit(message)

def correct(db,config,login,directory,subject,actor):
    expected=str(uuid.UUID(directory))
    old=str(uuid.UUID(bytes_le=uuid.UUID(directory).bytes))
    require(old!=expected and uuid.UUID(subject).int,"Invalid identity arguments")
    require(config["Kratos"]["Database"]=="FFP" and config["Kratos"]["FfpTestXafAdministrators"] is True
            and config["StockCount"]["EnableProcessing"] is False,"Expected read-only FFP test mode")
    rows=db.execute("""SELECT a.account_id,i.scope_id,i.subject_id FROM common_security_accounts a
        JOIN common_security_identities i USING(application_id,account_id)
        WHERE a.application_id='ffp-mobile' AND a.login_name=? AND a.population=3 AND a.status=1
        AND i.provider_id='active-directory' AND i.provider_kind=0""",(login,)).fetchall()
    require(len(rows)==1,"Expected one active administrator")
    account,scope,bound=rows[0]
    require(account in config["Devices"]["AdministratorAccountIds"] and bound==subject and scope in (old,expected),
            "Administrator or AD subject mismatch. No change.")
    require(not db.execute("""SELECT 1 FROM common_security_revoked_identities WHERE application_id='ffp-mobile'
        AND provider_id='active-directory' AND scope_id IN (?,?) AND subject_id=?""",(old,expected,subject)).fetchone(),
        "Revoked identity. No change.")
    erp=config["FfpManager"]
    for app in (erp,erp["Applications"]["field-officers"],erp["Applications"]["security-post"]):
        b=app["Bindings"][account]
        require(b["DirectoryId"] in (old,expected) and b["SubjectId"]==subject and uuid.UUID(b["UserId"]).int,
                "Unexpected XAF binding. No change.")
        b["DirectoryId"]=expected
    if scope==expected:
        return
    require(db.execute("""UPDATE common_security_identities SET scope_id=? WHERE application_id='ffp-mobile'
        AND account_id=? AND provider_id='active-directory' AND subject_id=? AND scope_id=?""",
        (expected,account,subject,old)).rowcount==1,"Unexpected identity row count")
    db.execute("UPDATE common_security_accounts SET session_version=session_version+1 WHERE application_id='ffp-mobile' AND account_id=?",(account,))
    db.execute("""INSERT INTO common_security_account_events
        (application_id,event_id,account_id,actor_id,action,occurred_at)
        VALUES ('ffp-mobile',?,?,?,'DirectoryGuidByteOrderCorrected',?)""",
        (str(uuid.uuid4()),account,actor,datetime.datetime.now(datetime.timezone.utc).isoformat()))

def main():
    require(os.geteuid()==0 and len(sys.argv)==4,"Run via sudo with login, domain GUID and subject GUID")
    os.umask(0o077)
    svc="aegis-ffpmobile-services"
    user=pwd.getpwnam(svc)
    path=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
    data=pathlib.Path("/var/lib")/svc/"accounts.db"
    st=path.lstat()
    require(st.st_uid==0 and st.st_gid==user.pw_gid and stat.S_ISREG(st.st_mode) and not st.st_mode&0o027,
            "Check settings permissions")
    require(stat.S_ISREG(data.lstat().st_mode) and data.stat().st_uid==user.pw_uid,"Check account store")
    backup=pathlib.Path(tempfile.mkdtemp(dir="/root",prefix="ffpmobile-guid-"))
    print("Protected backup:",backup,flush=True)
    raw=path.read_bytes()
    c=json.loads(raw)
    (backup/"settings.json").write_bytes(raw)
    subprocess.run(["systemctl","stop",svc],check=True)
    try:
        with sqlite3.connect(data.as_uri()+"?mode=rw",uri=True) as db:
            db.execute("pragma trusted_schema=off")
            with sqlite3.connect(backup/"accounts.db") as copy:
                db.backup(copy)
            db.execute("begin immediate")
            correct(db,c,*sys.argv[1:],"sudo:"+os.environ.get("SUDO_USER","root"))
            require(path.read_bytes()==raw,"Settings changed. Retry.")
            with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
                f.write(json.dumps(c,indent=2).encode())
                f.flush()
                os.fchown(f.fileno(),0,user.pw_gid)
                os.fchmod(f.fileno(),0o640)
                os.fsync(f.fileno())
            os.replace(f.name,path)
        db.close()
    finally:
        subprocess.run(["systemctl","start",svc],check=True)
    print("Directory binding verified for the administrator and three applications.")
    subprocess.run(["curl","--noproxy","*","--resolve","mobile-api.ffpja.org:443:127.0.0.1",
        "--retry","6","--retry-delay","2","--max-time","18","-fsS","https://mobile-api.ffpja.org/health/ready"],check=True)
    print()

if __name__=="__main__":
    main()
