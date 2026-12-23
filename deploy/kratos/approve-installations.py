#!/usr/bin/python3
"""Approve only explicit, verified installation IDs through the loopback admin API."""
import base64,getpass,json,re,subprocess,sys

def require(ok,msg):
    if not ok:
        raise SystemExit(msg)

def plan(rows,targets):
    known={d["id"]:d for d in rows}
    actions=[]
    for app,key in targets.items():
        row=known.get(key)
        require(row and row["application"]==app,app+" not found or wrong application. Check installation ID.")
        require(row["status"] in (0,1),app+" suspended or revoked. Refusing.")
        if row["status"]==0:
            actions.append((app,key))
    return actions

def main():
    require(sys.stdin.isatty() and 3<=len(sys.argv)<=5,"Usage: approve-installations.py ADMIN application=ID ...")
    targets={}
    for arg in sys.argv[2:]:
        app,_,key=arg.partition("=")
        require(app in {"warehouse-operations","field-officers","security-post"} and
                re.fullmatch("[0-9A-F]{64}",key) and app not in targets,"Invalid application or installation ID")
        targets[app]=key
    require(re.fullmatch("[A-Za-z0-9_.-]+",sys.argv[1]),"Expected AD account name")
    password=getpass.getpass("AD password for "+sys.argv[1]+" (hidden): ")
    require(password,"Missing password")
    header=base64.b64encode((sys.argv[1]+":"+password).encode()).decode()
    del password
    def request(path="",method="GET"):
        result=subprocess.run(["curl","-q","--noproxy","*","--resolve","mobile-api.ffpja.org:443:127.0.0.1",
            "--silent","--show-error","--max-time","25","--header","@-","--request",method,
            *(["--header","Content-Length: 0"] if method=="PUT" else []),
            "--write-out","\\n%{http_code}","https://mobile-api.ffpja.org/api/admin/devices"+path],
            input="Authorization: Basic "+header+"\n",capture_output=True,text=True,timeout=30)
        body,_,code=result.stdout.rpartition("\n")
        require(result.returncode==0 and code==("200" if method=="GET" else "204"),
                "Admin API "+method+" HTTP "+code+". "+{"400":"Request rejected before approval. Check method, length and status.","403":"Administrator access denied.","429":"Wait one minute before retrying.","409":"Status changed. Refresh the list."}.get(code,"Check Bridge availability." ))
        return json.loads(body) if method=="GET" else None
    actions=plan(request(),targets)
    for app,key in actions:
        print("Pending",app,key)
    if actions:
        require(input("Approve these installations? Type YES: ")=="YES","Cancelled")
    for app,key in actions:
        request("/"+key+"/status/Approved","PUT")
        print("Approved",app)
    require(not plan(request(),targets),"Approval verification failed")
    print("Verified all selected installations are approved.")

if __name__=="__main__":
    main()
