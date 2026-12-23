#!/usr/bin/python3
"""Enable only the team processor after deploying the matching read-only release."""
import getpass, json, os, re, runpy, ssl, subprocess, sys, tempfile, time, urllib.request
from pathlib import Path

here=Path(__file__).resolve().parent
config=Path("/etc/aegis/ffpmobile/appsettings.private.json")
validator=Path("/usr/local/sbin/ffpmobile-validate")
service="aegis-ffpmobile-services"
probe="/usr/local/sbin/ffpmobile-probe"
release=here.parent.name

def verify(condition,message):
    if not condition:
        raise SystemExit(message)

def healthy():
    for attempt in range(10):
        time.sleep(3)
        if subprocess.run([probe,release],capture_output=True).returncode==0:
            return True
    return False

def activate():
    os.umask(0o077)
    verify(os.geteuid()==0 and sys.stdin.isatty(),"Run interactively with sudo")
    verify(re.fullmatch("[0-9a-f]{32}",release) and
        Path("/opt/aegis-ffpmobile-services/current/release-id").read_text().strip()==release,
        "Deploy this release first")
    subprocess.run([probe,release],check=True)
    subprocess.run([str(validator)],check=True)
    c=json.loads(config.read_bytes())
    s=c["CommonSecrets"]["Providers"]["PrimarySecrets"]["Settings"]
    verify(c["Kratos"]["Database"]=="FFP" and c["Kratos"]["FfpTestXafAdministrators"] is True
        and c["StockCount"]["EnableProcessing"] is False and s["BasePath"]=="aegis/ffpmobile-test"
        and s["Address"].rstrip("/")=="https://openbao.ffpja.org"
        and s["SecretIdFile"]==str(config.parent/"openbao-secret-id"),"Expected commissioned FFP reader")
    lib=runpy.run_path(str(here/"install-test-approle.py"))
    call=lib["call"]
    call.__globals__["opener"]=urllib.request.build_opener(urllib.request.ProxyHandler({}),lib["NoRedirect"](),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    name="ffpmobile-test"
    policy="sys/policies/acl/"+name
    keys=["ffpmobile-inventory-readonly","ffpmobile-xaf-service-token","ffpmobile-count-processor"]
    rules=['path "secret/data/aegis/ffpmobile-test/'+k+'" { capabilities = ["read"] }' for k in keys]
    admin=getpass.getpass("Temporary OpenBao policy token (hidden): ").strip()
    verify(admin,"Token required")
    current=call(policy,token=admin)["data"]["policy"].strip()
    verify(current in ("\n".join(rules[:2]),"\n".join(rules)),"Unexpected policy. No change made.")
    if current!="\n".join(rules):
        call(policy,{"policy":"\n".join(rules)},admin)
    del admin
    auth=call("auth/approle/login",{"role_id":s["RoleId"],"secret_id":Path(s["SecretIdFile"]).read_text().strip()})["auth"]
    token=auth["client_token"]
    try:
        verify(name in auth["policies"] and set(auth["policies"])<={name,"default"},"Unexpected role")
        value=call("secret/data/aegis/ffpmobile-test/"+keys[-1],token=token)["data"]["data"]["value"]
        verify(value.startswith("Server=tcp:jmdb01.fftpj.local,1433;Database=FFP;Encrypt=True;TrustServerCertificate=True;User ID=FFPMobile_FFP_TeamProcessor;Password="),"Unexpected processor")
        del value
    finally:
        call("auth/token/revoke-self",{},token)
    backup=Path(tempfile.mkdtemp(prefix="ffpmobile-before-teams-",dir="/root"))
    print("Protected settings and validator backup",backup)
    for p in (config,validator):
        subprocess.run(["cp","-a",str(p),str(backup/p.name)],check=True)
    def replace(path,data):
        st=path.stat()
        with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
            f.write(data)
            os.fchown(f.fileno(),st.st_uid,st.st_gid)
            os.fchmod(f.fileno(),st.st_mode & 0o777)
        os.replace(f.name,path)
    c["StockCount"].update(EnableProcessing=True,FfpTeamOnly=True,ConnectionSecret=keys[-1])
    try:
        replace(validator,(here/"ffpmobile-validate").read_bytes())
        replace(config,json.dumps(c,indent=2).encode())
        subprocess.run([str(validator)],check=True)
        subprocess.run(["systemctl","restart",service],check=True)
        verify(healthy(),"Team readiness failed")
    except BaseException:
        for p in (config,validator):
            replace(p,(backup/p.name).read_bytes())
        subprocess.run(["systemctl","restart",service],check=True)
        print("Reader configuration restored. Healthy:",healthy())
        raise
    print("FFP team processor ready. Verify assigned leaders on tablets.")

try:
    activate()
except Exception as exc:
    sys.exit("Team setup stopped: "+type(exc).__name__+". Check policy, processor and Mobile health.")
