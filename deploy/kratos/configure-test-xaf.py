#!/usr/bin/python3
import json,os,pathlib,pwd,stat,subprocess,sys,tempfile

def require(ok,msg):
    if not ok:
        sys.exit(msg)

def validate(c):
    require(c["Kratos"]["Database"]=="FFP" and c["StockCount"]["EnableProcessing"] is False,
            "Only read-only FFP testing is allowed")
    erp=c["FfpManager"]
    require(not erp.get("DemoData") and not erp.get("UseXafAdministrativeRoles"),"Unexpected authorization settings")
    for app in (erp,erp["Applications"]["field-officers"],erp["Applications"]["security-post"]):
        require(not app.get("PermissionServiceOrigin") and app["Bindings"],"External evaluator present or bindings missing")
    s=c["CommonSecrets"]["Providers"]["PrimarySecrets"]["Settings"]
    require(s["BasePath"]=="aegis/ffpmobile-test" and s.get("RoleId") and
            s["SecretIdFile"]=="/etc/aegis/ffpmobile/openbao-secret-id" and pathlib.Path(s["SecretIdFile"]).is_file(),
            "FFP test AppRole required")

def main():
    require(os.geteuid()==0 and sys.argv[1:] in (["--check"],["--enable"]),"Use the FFP commissioning wrapper")
    svc="aegis-ffpmobile-services"
    require(subprocess.run(["systemctl","is-active","--quiet",svc]).returncode==3 and
            not os.path.lexists("/opt/"+svc+"/current"),"Initial commissioning only")
    path=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
    st=path.lstat()
    require(stat.S_ISREG(st.st_mode) and st.st_uid==0 and st.st_gid==pwd.getpwnam(svc).pw_gid
            and not st.st_mode&0o027,"Unsafe configuration permissions")
    raw=path.read_bytes()
    c=json.loads(raw)
    validate(c)
    if sys.argv[1]=="--enable" and not c["Kratos"].get("FfpTestXafAdministrators"):
        os.umask(0o077)
        c["Kratos"]["FfpTestXafAdministrators"]=True
        with tempfile.NamedTemporaryFile(dir=path.parent,prefix="before-test-xaf.",delete=False) as b:
            b.write(raw)
            b.flush()
            os.fsync(b.fileno())
            print("Private settings backup:",b.name)
        with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
            f.write(json.dumps(c,indent=2).encode())
            f.flush()
            os.fchown(f.fileno(),0,st.st_gid)
            os.fchmod(f.fileno(),0o640)
            os.fsync(f.fileno())
        require(path.read_bytes()==raw,"Settings changed. Retry.")
        os.replace(f.name,path)
    print("FFP test commissioning settings checked.")

if __name__=="__main__":
    main()
