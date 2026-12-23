#!/usr/bin/python3
"""FFP-only provisioning. Run interactively as the authorized SQL administrator."""
import argparse, getpass, json, os, pathlib, re, secrets, ssl, subprocess, sys, tempfile, urllib.error, urllib.request

HERE=pathlib.Path(__file__).resolve().parent
processor=sys.argv[1:2]==["--team-processor"]
if processor:
    sys.argv.pop(1)
profile="processor" if processor else "reader"
LOGIN="FFPMobile_FFP_TeamProcessor" if processor else "FFPMobile_FFP_Reader"
SECRET="secret/data/aegis/ffpmobile-test/"+("ffpmobile-count-processor" if processor else "ffpmobile-inventory-readonly")
BASE="https://openbao.ffpja.org/v1/"
SQLCMD="/opt/mssql-tools18/bin/sqlcmd"
SERVER="tcp:jmdb01.fftpj.local,1433"
PREFIX="Server="+SERVER+";Database=FFP;Encrypt=True;TrustServerCertificate=True;User ID="+LOGIN+";Password="

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):
        return None

def provision_secret(token):
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect(),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    password=secrets.token_hex(32)+"!fF7"
    body=json.dumps({"options":{"cas":0},"data":{"value":PREFIX+password}}).encode()
    req=urllib.request.Request(BASE+SECRET,data=body,headers={"X-Vault-Token":token,"Content-Type":"application/json"})
    try:
        with opener.open(req,timeout=15) as response:
            if response.status not in (200,204):
                raise SystemExit("Unexpected secret response. SQL unchanged.")
    except urllib.error.HTTPError as e:
        raise SystemExit("OpenBao rejected create-only secret write (HTTP %s). Check policy and existing key. SQL unchanged."%e.code)
    return password

def sql(env,script,password=None,sensitive=False):

    args=[SQLCMD,"-Nm","-I","-S",SERVER,"-d","FFP","-l","8","-t","25","-b","-x","-W"]
    args.append("-C")
    if password is None:
        args+=["-E"]
    else:
        args+=["-U",LOGIN]
        env=dict(env,SQLCMDPASSWORD=password)
    result=subprocess.run(args,env=env,input=script,text=True,capture_output=True,timeout=45)
    if result.returncode:
        if not sensitive:
            print((result.stderr+result.stdout)[:1200],file=sys.stderr)
        raise SystemExit("SQL step failed. Verify database and OpenBao state before retrying.")
    if not sensitive:
        print(result.stdout.strip())

def main():
    a=argparse.ArgumentParser()
    a.add_argument("--principal",default="FWright@FFTPJ.LOCAL")
    a.add_argument("--create-"+profile,dest="create_login",action="store_true")
    args=a.parse_args()
    print("SQL encryption required. Server certificate trusted without validation.")
    if os.geteuid()==0 or not sys.stdin.isatty() or not re.fullmatch(r"[A-Za-z0-9_.-]+@FFTPJ\.LOCAL",args.principal):
        raise SystemExit("Use an interactive non-root account and a valid FFTPJ.LOCAL principal.")
    os.umask(0o077)
    preflight=(HERE/(profile+"-preflight.sql")).read_text()
    template=(HERE/("create-ffp-"+profile+".sql.in")).read_text()
    if processor:
        template=template.replace("__CHECK__",(HERE/"check-ffp-processor.sql").read_text())
    if template.count("__GENERATED_PASSWORD__")!=1:
        raise SystemExit("Invalid SQL template")
    with tempfile.TemporaryDirectory() as d:
        env={"HOME":d,"PATH":"/usr/bin:/bin","KRB5CCNAME":"FILE:"+d+"/ticket"}
        subprocess.run(["/usr/bin/kinit","-l","5m",args.principal],env=env,check=True)
        try:
            sql(env,preflight)
            if not args.create_login:
                print("Preflight only. Nothing was created.")
                return
            token=getpass.getpass("OpenBao token with create permission on the test "+profile+" key (hidden): ").strip()
            if not token:
                raise SystemExit("Token required")
            password=provision_secret(token)
            del token
            print("New test "+profile+" secret saved. Creating SQL identity.")
            sql(env,preflight+"\n"+template.replace("__GENERATED_PASSWORD__",password),sensitive=True)
            print("Identity created. Verifying dedicated login.")
            sql(env,(HERE/("check-ffp-"+profile+".sql")).read_text(),password)
        finally:
            subprocess.run(["/usr/bin/kdestroy"],env=env,check=False)

if __name__=="__main__":
    try:
        main()
    except Exception as exc:
        sys.exit("Provisioning stopped: "+type(exc).__name__+". Check SQL and OpenBao state before retrying.")
