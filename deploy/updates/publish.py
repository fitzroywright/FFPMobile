#!/usr/bin/env python3
"""Install a signed package in its private release history and advance the static feed atomically."""
import base64, fcntl, hashlib, json, os, pathlib, re, shutil, subprocess, sys, tempfile

ROOT = pathlib.Path("/srv/ffpmobile-updates")
PINS = {
    "org.ffp.mobile.warehouse": "9d7ca3babc162a23f078606adb49fe4289a54a783f3acc61cb219a7539590ac8",
    "org.ffp.mobile.fieldofficers": "46f430c9fe9772452420b7a54bf30e8a2098ec22c6d2291154a28277dc3aafd1",
    "org.ffp.mobile.security": "871b3e5926aefd5286f3ed8082ff4f5c617168eb06df202a5d07a56e45b25501",
}

def require(test, message):
    if not test:
        raise SystemExit(message)

def verify(folder, manifest):
    require(len(manifest) <= 32768, "Manifest too large")
    raw, sig = [base64.b64decode(v,validate=True) for v in manifest.strip().split(b".")]
    release = json.loads(raw)
    pkg = release["package"]
    cert = (folder/"signer.cer").read_bytes()
    require(pkg in PINS and hashlib.sha256(cert).hexdigest()==PINS[pkg], "Unrecognized signing identity")
    with tempfile.TemporaryDirectory() as path:
        key = pathlib.Path(path)/"pub.pem"
        signature = pathlib.Path(path)/"sig"
        key.write_bytes(subprocess.check_output(["openssl","x509","-inform","DER","-pubkey","-noout"],input=cert))
        signature.write_bytes(sig)
        subprocess.run(["openssl","dgst","-sha256","-verify",key,"-signature",signature],input=raw,check=True)
    code=release["versionCode"]
    require(release["schema"]==1 and type(code)==int and 1<=release["minimumSupported"]<=code<=2100000000, "Invalid version")
    require(re.fullmatch("[0-9a-f]{64}",release["sha256"]), "Invalid digest")
    return release

def check_stage(folder,expected,code):
    require(folder.stat().st_mode & 0o077 == 0,"Staging directory must be private")
    release=verify(folder,(folder/"latest.signed").read_bytes())
    require(release["package"]==expected and release["versionCode"]==code,"Wrong application or version")
    feed=ROOT/"updates"/expected/"stable"
    latest=feed/"latest.signed"
    if latest.exists():
        prior=verify(folder,latest.read_bytes())
        require(prior["package"]==expected and code>prior["versionCode"],"Expected a newer release")
    require(not (ROOT/"history"/expected/f"{code}.signed").exists(),"Version already archived")
    digest=release["sha256"]
    apk=folder/f"{code}-{digest}.apk"
    require(apk.stat().st_size==release["bytes"] and 0<release["bytes"]<=512*1024*1024,"Size mismatch")
    with apk.open("rb") as contents:
        require(hashlib.file_digest(contents,"sha256").hexdigest()==digest,"Hash mismatch")
    print("Verified",expected,code,release["versionName"],release["bytes"],digest)

def publish(folder):
    signed=(folder/"latest.signed").read_bytes()
    release=verify(folder,signed)
    pkg=release["package"]
    code=release["versionCode"]
    digest=release["sha256"]
    name=f"{code}-{digest}.apk"
    feed=ROOT/"updates"/pkg/"stable"
    archive=ROOT/"history"/pkg
    feed.mkdir(parents=True,exist_ok=True)
    archive.mkdir(parents=True,exist_ok=True)
    latest=feed/"latest.signed"
    history=archive/f"{code}.signed"
    with (archive/"lock").open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        if latest.exists():
            prior=verify(folder,latest.read_bytes())
            require(prior["package"]==pkg and (code>prior["versionCode"] or latest.read_bytes()==signed),
                    "Refusing downgrade or version reuse")
        require(not history.exists() or history.read_bytes()==signed,"Version already archived")
        with tempfile.TemporaryDirectory(dir=ROOT) as temp:
            tmp=pathlib.Path(temp)
            apk=tmp/name
            shutil.copyfile(folder/name,apk)
            require(apk.stat().st_size==release["bytes"] and 0<release["bytes"]<=512*1024*1024,"Size mismatch")
            with apk.open("rb") as contents:
                require(hashlib.file_digest(contents,"sha256").hexdigest()==digest,"Hash mismatch")
            apk.chmod(0o644)
            os.replace(apk,feed/name)
            for target in (history,latest):
                pending=tmp/"manifest"
                pending.write_bytes(signed)
                pending.chmod(0o644)
                os.replace(pending,target)
            print(f"Published {pkg} code {code} SHA256 {digest}")

if __name__ == "__main__":
    os.umask(0o022)
    if len(sys.argv)==5 and sys.argv[2]=="--check":
        check_stage(pathlib.Path(sys.argv[1]),sys.argv[3],int(sys.argv[4]))
    elif len(sys.argv)==2:
        publish(pathlib.Path(sys.argv[1]))
    else:
        sys.exit("Expected directory and optional --check PACKAGE CODE")
