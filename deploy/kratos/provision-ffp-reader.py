#!/usr/bin/python3
"""FFP-only provisioning. Run interactively as the authorized SQL administrator."""
import argparse, getpass, json, os, pathlib, re, secrets, ssl, subprocess, sys, tempfile, urllib.error, urllib.request

HERE=pathlib.Path(__file__).resolve().parent
LOGIN="FFPMobile_FFP_Reader"
SECRET="secret/data/aegis/ffpmobile-test/ffpmobile-inventory-readonly"
BASE="https://openbao.ffpja.org/v1/"
SQLCMD="/opt/mssql-tools18/bin/sqlcmd"
SERVER="tcp:jmdb01.fftpj.local,1433"
PREFIX="Server="+SERVER+";Database=FFP;Encrypt=True;TrustServerCertificate=False;User ID="+LOGIN+";Password="

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):
        return None

def provision_secret(token,trust_reader):
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect(),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    password=secrets.token_hex(32)+"!fF7"
    prefix=PREFIX.replace("TrustServerCertificate=False","TrustServerCertificate=True") if trust_reader else PREFIX
    body=json.dumps({"options":{"cas":0},"data":{"value":prefix+password}}).encode()
    req=urllib.request.Request(BASE+SECRET,data=body,headers={"X-Vault-Token":token,"Content-Type":"application/json"})
    try:
        with opener.open(req,timeout=15) as response:
            if response.status not in (200,204):
                raise SystemExit("Unexpected secret response. SQL unchanged.")
    except urllib.error.HTTPError as e:
        raise SystemExit("OpenBao rejected create-only secret write (HTTP %s). Check policy and existing key. SQL unchanged."%e.code)
    return password

def sql(env,script,password=None,sensitive=False,diagnostic=False,trust_reader=False):
    args=[SQLCMD,"-Nm","-S",SERVER,"-d","FFP","-l","8","-t","25","-b","-x","-W"]
    if trust_reader:
        args.append("-C")
    if diagnostic:
        if sensitive or password is not None or script!=(HERE/"reader-preflight.sql").read_text():
            raise SystemExit("Certificate exception restricted to the preflight")
        args.append("-C")
        print("Read-only preflight with mandatory encryption and SQL certificate verification skipped once.")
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
    mode=a.add_mutually_exclusive_group()
    mode.add_argument("--create-reader",action="store_true")
    mode.add_argument("--trust-ffp-test-once",action="store_true")
    a.add_argument("--trust-ffp-test-reader",action="store_true",
        help="Use encrypted SQL without certificate validation only for this FFP reader, including the stored connection.")
    args=a.parse_args()
    if args.trust_ffp_test_reader and not args.create_reader:
        a.error("--trust-ffp-test-reader requires --create-reader")
    trust=args.trust_ffp_test_reader
    if trust:
        print("FFP test only: encrypted SQL, server certificate verification skipped for provisioning and reader use.")
    if os.geteuid()==0 or not sys.stdin.isatty() or not re.fullmatch(r"[A-Za-z0-9_.-]+@FFTPJ\.LOCAL",args.principal):
        raise SystemExit("Use an interactive non-root account and a valid FFTPJ.LOCAL principal.")
    os.umask(0o077)
    preflight=(HERE/"reader-preflight.sql").read_text()
    template=(HERE/"create-ffp-reader.sql.in").read_text()
    if template.count("__GENERATED_PASSWORD__")!=1:
        raise SystemExit("Invalid SQL template")
    with tempfile.TemporaryDirectory() as d:
        env={"HOME":d,"PATH":"/usr/bin:/bin","KRB5CCNAME":"FILE:"+d+"/ticket"}
        subprocess.run(["/usr/bin/kinit","-l","5m",args.principal],env=env,check=True)
        try:
            sql(env,preflight,diagnostic=args.trust_ffp_test_once,trust_reader=trust)
            if not args.create_reader:
                print("Preflight only. Nothing was created.")
                return
            token=getpass.getpass("OpenBao token with create permission on the test reader key (hidden): ").strip()
            if not token:
                raise SystemExit("Token required")
            password=provision_secret(token,trust)
            del token
            print("New test reader secret saved. Creating SQL identity.")
            sql(env,preflight+"\n"+template.replace("__GENERATED_PASSWORD__",password),sensitive=True,trust_reader=trust)
            print("Reader created. Verifying dedicated login.")
            sql(env,(HERE/"check-ffp-reader.sql").read_text(),password,trust_reader=trust)
        finally:
            subprocess.run(["/usr/bin/kdestroy"],env=env,check=False)

if __name__=="__main__":
    try:
        main()
    except Exception as exc:
        sys.exit("Provisioning stopped: "+type(exc).__name__+". Check SQL and OpenBao state before retrying.")
