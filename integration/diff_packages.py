"""Differential check of the remote APK parser. For every package bugbane hashed and
parsed on the target, pull the same APK through the harness's own adb and recompute what
the app reported: the four digests, the tracked entries (assets/, res/raw/, res/xml/,
lib/) and the signer certificate SHA-256s from apksigner. Pulling through adb reads the
target, it writes nothing on it.

CLI: diff_packages.py <file.zip.age|file.zip> <passphrase> --serial <target> [--min N] [--apksigner path]
"""

import argparse
import glob
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

TRACKED = ("assets/", "res/raw/", "res/xml/", "lib/")


def load(path, passphrase):
    data = open(path, "rb").read()
    if path.endswith(".age"):
        import pyrage
        data = pyrage.passphrase.decrypt(data, passphrase)
    return zipfile.ZipFile(io.BytesIO(data))


def find_apksigner(explicit):
    if explicit:
        return explicit
    found = shutil.which("apksigner")
    if found:
        return found
    for root in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")):
        if root:
            candidates = sorted(glob.glob(os.path.join(root, "build-tools", "*", "apksigner")))
            if candidates:
                return candidates[-1]
    raise AssertionError("apksigner not found; install a build-tools package or pass --apksigner")


def signer_sha256s(apksigner, apk):
    out = subprocess.run([apksigner, "verify", "--print-certs", "--min-sdk-version", "24", apk],
                         capture_output=True, text=True)
    if out.returncode != 0:
        raise AssertionError("apksigner failed on %s: %s" % (apk, (out.stdout + out.stderr).strip()))
    return sorted(set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", out.stdout)))


def expected(apk):
    digests = {n: hashlib.new(n) for n in ("md5", "sha1", "sha256", "sha512")}
    with open(apk, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            for d in digests.values():
                d.update(chunk)
    with zipfile.ZipFile(apk) as z:
        entries = sorted(set(n for n in z.namelist() if not n.endswith("/") and n.startswith(TRACKED)))
    return {n: d.hexdigest() for n, d in digests.items()}, entries


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("archive")
    ap.add_argument("passphrase")
    ap.add_argument("--serial", required=True, help="adb serial of the acquired device")
    ap.add_argument("--min", type=int, default=1, help="packages that must have been compared")
    ap.add_argument("--apksigner", default=None)
    args = ap.parse_args()
    apksigner = find_apksigner(args.apksigner)
    records = json.loads(load(args.archive, args.passphrase).read("packages.json"))
    compared = 0
    problems = []
    with tempfile.TemporaryDirectory() as tmp:
        for rec in records:
            for f in rec.get("files") or []:
                local = os.path.join(tmp, "apk")
                pull = subprocess.run(["adb", "-s", args.serial, "pull", f["path"], local], capture_output=True, text=True)
                if pull.returncode != 0:
                    problems.append("%s: pull failed: %s" % (f["path"], pull.stderr.strip()))
                    continue
                digests, entries = expected(local)
                for name, value in digests.items():
                    if f.get(name) != value:
                        problems.append("%s: %s %r, expected %s" % (f["path"], name, f.get(name), value))
                if sorted(f.get("infiles") or []) != entries:
                    problems.append("%s: infiles %s, expected %s" % (f["path"], sorted(f.get("infiles") or []), entries))
                certs = sorted(c.get("sha256", "") for c in f.get("certificates") or [])
                if certs != signer_sha256s(apksigner, local):
                    problems.append("%s: certificates %s, expected %s" % (f["path"], certs, signer_sha256s(apksigner, local)))
                compared += 1
                print("compared %s %s" % (rec.get("name"), f["path"]), flush=True)
    if problems:
        raise AssertionError("remote parse differs from the pulled APKs:\n  " + "\n  ".join(problems))
    if compared < args.min:
        raise AssertionError("only %d APKs compared, expected at least %d" % (compared, args.min))
    print("diff OK: %d APKs match the host-side parse" % compared, flush=True)


if __name__ == "__main__":
    try:
        main()
    except AssertionError as e:
        print("FAIL: %s" % e, file=sys.stderr, flush=True)
        sys.exit(1)
