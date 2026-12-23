#!/usr/bin/python3
"""Report configuration gaps without printing values or contacting external services."""
import json, pathlib, urllib.parse, uuid
p=pathlib.Path("/etc/aegis/ffpmobile/appsettings.private.json")
c=json.loads(p.read_text())
erp=c.get("FfpManager",{})
def report(name,ok):
    print(name, "present" if ok else "MISSING OR INVALID")
def origin(value):
    u=urllib.parse.urlsplit(value or "")
    return u.scheme=="https" and u.hostname and "replace" not in u.hostname and not u.username and not u.password and not u.query and not u.fragment and u.path in ("","/")
def bound(data):
    try:
        return data and all(user and all(uuid.UUID(b[k]).int for k in ("DirectoryId","SubjectId","UserId")) for user,b in data.items())
    except (KeyError,ValueError,TypeError,AttributeError):
        return False
for app in ("warehouse","field-officers","security-post"):
    section=erp if app=="warehouse" else erp.get("Applications",{}).get(app,{})
    if c.get("Kratos",{}).get("FfpTestXafAdministrators"):
        print(app,"built-in FFP test administrator check")
    else:
        report(app+" XAF HTTPS origin",origin(section.get("PermissionServiceOrigin")))
    report(app+" XAF bindings",bound(section.get("Bindings")))
report("Device administrators",c.get("Devices",{}).get("AdministratorAccountIds"))
report("Directory servers",c.get("Security",{}).get("ActiveDirectory",{}).get("Servers"))
s=c.get("CommonSecrets",{}).get("Providers",{}).get("PrimarySecrets",{}).get("Settings",{})
report("OpenBao HTTPS origin",origin(s.get("Address")))
report("OpenBao role",s.get("RoleId"))
report("OpenBao secret ID file",s.get("SecretIdFile") and pathlib.Path(s["SecretIdFile"]).is_file())
print("Presence check only. Run ffpmobile-validate before activation.")
