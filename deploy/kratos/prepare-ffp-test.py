#!/usr/bin/python3
"""First commissioning only. Preserve existing settings, refuse populated identities."""
import json, pathlib, os, pwd, stat, hashlib, sys, tempfile, subprocess, uuid
def require(ok, message):
    if not ok:
        sys.exit(message)

os.umask(0o077)
require(os.geteuid()==0 and len(sys.argv)==3, "Run as root with expected AD login and verified database SHA256")
svc="aegis-ffpmobile-services"
owner=pwd.getpwnam(svc)
stage=pathlib.Path(__file__).resolve().parent
config=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
store=pathlib.Path("/var/lib")/svc/"accounts.db"
require(subprocess.run(["systemctl","is-active","--quiet",svc]).returncode==3 and
        not pathlib.Path("/opt",svc,"current").is_symlink(),"Initial deployment only")
require(not list(store.parent.glob("accounts.db*")), "Existing account store detected. Preserve and review it.")
require(not config.is_symlink() and config.stat().st_uid==0 and stat.S_ISREG(config.stat().st_mode)
        and not config.stat().st_mode & 0o027, "Unsafe configuration permissions")
c=json.loads(config.read_bytes())
require(not c["Devices"]["AdministratorAccountIds"] and c.get("Kratos",{}).get("Database") in (None,"FFP"),
        "Existing administrator or production target detected")
settings=c["CommonSecrets"]["Providers"]["PrimarySecrets"]["Settings"]
require(not settings.get("RoleId") and not c["StockCount"]["EnableProcessing"],"Review existing role or count processing")
data=(stage/"accounts.db").read_bytes()
require(hashlib.sha256(data).hexdigest()==sys.argv[2].lower(),"Account store digest mismatch")
# Derive the authorized ID from the checked store, never from a sidecar.
import sqlite3
db=sqlite3.connect(":memory:")
db.deserialize(data)
db.execute("pragma trusted_schema=off")
db.execute("pragma query_only=on")
rows=db.execute("select account_id, login_name from common_security_accounts where application_id='ffp-mobile'").fetchall()
require(len(rows)==1 and rows[0][1]==sys.argv[1],"Unexpected initial account")
admin=str(uuid.UUID(rows[0][0]))
require(db.execute("select provider_id, account_id from common_security_identities").fetchall()==[("active-directory",admin)],"Unexpected identity binding")
c["Devices"]["AdministratorAccountIds"]=[admin]
c.setdefault("Kratos",{})["Database"]="FFP"
settings["BasePath"]="aegis/ffpmobile-test"
backup=config.with_name("appsettings.before-ffp-test.json")
def exclusive(path,content,uid,gid,mode):
    with path.open("xb") as f:
        f.write(content)
        f.flush()
        os.fchown(f.fileno(),uid,gid)
        os.fchmod(f.fileno(),mode)
        os.fsync(f.fileno())
exclusive(backup,config.read_bytes(),0,0,0o600)
with tempfile.NamedTemporaryFile(dir=config.parent,delete=False) as f:
    f.write(json.dumps(c,indent=2).encode())
    f.flush()
    os.fchown(f.fileno(),0,owner.pw_gid)
    os.fchmod(f.fileno(),0o640)
    os.fsync(f.fileno())
    exclusive(store,data,owner.pw_uid,owner.pw_gid,0o600)
    os.replace(f.name,config)
print("FFP test target and initial device administrator configured. Service remains inactive.")
