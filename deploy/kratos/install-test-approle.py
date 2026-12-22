#!/usr/bin/python3
"""Install an already approved, dedicated FFP test AppRole. No administrator token required."""
import getpass, json, os, pathlib, pwd, stat, sys, tempfile, urllib.request, urllib.error, ssl

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):
        return None

def check(ok,msg):
    if not ok:
        raise SystemExit(msg)

def call(route, data=None, token=None):
    headers={"Content-Type":"application/json"}
    if token:
        headers["X-Vault-Token"]=token
    request=urllib.request.Request("https://openbao.ffpja.org/v1/"+route,
        data=None if data is None else json.dumps(data).encode(),headers=headers)
    with opener.open(request,timeout=10) as response:
        raw=response.read(1048577)
        check(len(raw)<=1048576,"OpenBao response too large")
        return json.loads(raw) if raw else {}

def main():
    check(os.geteuid()==0 and sys.stdin.isatty(),"Run with sudo from an interactive terminal.")
    os.umask(0o077)
    config=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
    secret=config.parent/"openbao-secret-id"
    group=pwd.getpwnam("aegis-ffpmobile-services").pw_gid
    st=config.lstat()
    check(stat.S_ISREG(st.st_mode) and st.st_uid==0 and st.st_gid==group and not st.st_mode&0o027,"Unsafe settings permissions")
    c=json.loads(config.read_bytes())
    s=c["CommonSecrets"]["Providers"]["PrimarySecrets"]["Settings"]
    check(c["Kratos"]["Database"]=="FFP" and s["BasePath"]=="aegis/ffpmobile-test"
          and s["Address"].rstrip("/")=="https://openbao.ffpja.org" and s["MountPath"]=="secret"
          and s["AuthMountPath"]=="approle" and s["SecretIdFile"]==str(secret)
          and not s.get("RoleId") and not os.path.lexists(secret),"Expected an unconfigured FFP test AppRole")
    rid=getpass.getpass("FFP Mobile test RoleID (hidden): ").strip()
    sid=getpass.getpass("FFP Mobile test SecretID (hidden): ").strip()
    check(rid and sid,"Missing AppRole input")
    auth=call("auth/approle/login",{"role_id":rid,"secret_id":sid})["auth"]
    token=auth["client_token"]
    try:
        policies=set(auth["policies"])
        check("ffpmobile-test" in policies and policies<={"default","ffpmobile-test"},"Unexpected token policy")
        for key in ("ffpmobile-inventory-readonly","ffpmobile-xaf-service-token"):
            value=call("secret/data/aegis/ffpmobile-test/"+key,token=token)["data"]["data"]["value"]
            check(isinstance(value,str) and value.strip(),"Missing test secret value")
            del value
    finally:
        call("auth/token/revoke-self",{},token)
    s["RoleId"]=rid
    with tempfile.NamedTemporaryFile(dir=config.parent,delete=False) as f:
        temp=pathlib.Path(f.name)
        f.write(json.dumps(c,indent=2).encode())
        f.flush()
        os.fchown(f.fileno(),0,group)
        os.fchmod(f.fileno(),0o640)
        os.fsync(f.fileno())
    created=False
    try:
        with secret.open("xb") as f:
            created=True
            f.write(sid.encode())
            f.flush()
            os.fchown(f.fileno(),0,group)
            os.fchmod(f.fileno(),0o640)
            os.fsync(f.fileno())
        os.replace(temp,config)
    except BaseException:
        if created and temp.exists():
            secret.unlink(missing_ok=True)
        raise
    finally:
        temp.unlink(missing_ok=True)
    print("Validated FFP test secrets and installed protected AppRole settings.")

if __name__=="__main__":
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect(),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    try:
        main()
    except urllib.error.HTTPError as e:
        sys.exit("OpenBao refused the request (HTTP %d). Check AppRole, policy and KV paths."%e.code)
    except Exception as e:
        sys.exit("AppRole setup failed: "+type(e).__name__)
