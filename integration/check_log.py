"""Checks on the acquisition's command.log, the record of every shell command and sync
transfer the app sent to the target, read from the decrypted export.

  --no-writes        nothing may be written on the target: no redirect to a device path,
                     no rm/mv/cp/dd/touch/mkdir/tee/chmod, no gzip or unzip on a file,
                     no settings put, svc, setprop, pm install, no sync push. The only
                     exception is the bugreport module deleting bugreportz's own output.
  --budget           a clean remote run keeps packages batched: no per-APK command, at
                     least one batch, and a shell count within the budget for the number
                     of non-system packages in packages.json

Always prints a per-module table (shell commands, sync transfers, seconds, bytes) and
appends it to $GITHUB_STEP_SUMMARY when set.

CLI: check_log.py <file.zip.age|file.zip> <passphrase> [--no-writes] [--budget]
"""

import argparse
import io
import json
import math
import os
import re
import sys
import zipfile

# Command position: start, or after a list/pipe/group operator or a loop keyword, so a
# package name like com.rm.app inside an argument does not match.
POS = r"(?:^|[;|&(){]\s*|\b(?:do|then|else)\s+)"
WRITES = [
    (r"(?<![0-9&])>>?\s*(?!/dev/null|&)", "redirect to a device path"),
    (POS + r"(rm|mv|cp|dd|touch|mkdir|tee|chmod|chown|ln|truncate|setprop)\b", "file or property write"),
    (POS + r"gzip\s+(?!-c\b|-d\b)[^|;)]*\S", "gzip on a file"),
    (POS + r"unzip\s+(?!-[lp]\b)", "unzip extracting"),
    (r"\bsettings\s+put\b", "settings write"),
    (POS + r"svc\b", "svc state change"),
    (r"\bpm\s+(install|uninstall|clear|disable|enable)\b", "package manager write"),
]
# The one write allowed: the bugreport module deletes the report bugreportz itself wrote.
ALLOWED = [re.compile(r'^rm -f "(/data/user_de/\d+/com\.android\.shell/files/bugreports/|/bugreports/)bugreport-[^"]+\.zip"$')]


def load(path, passphrase):
    data = open(path, "rb").read()
    if path.endswith(".age"):
        import pyrage
        data = pyrage.passphrase.decrypt(data, passphrase)
    return zipfile.ZipFile(io.BytesIO(data))


def parse(log_text):
    """Per-module operations and outcome lines, in order. Setup commands land in 'setup'."""
    modules = {"setup": {"shell": [], "sync": [], "seconds": 0.0, "bytes": 0, "outcome": ""}}
    order = ["setup"]
    current = "setup"
    for line in log_text.splitlines():
        msg = line.split("] ", 1)[1] if "] " in line else line
        m = re.match(r"Running module (\S+)", msg)
        if m:
            current = m.group(1)
            modules[current] = {"shell": [], "sync": [], "seconds": 0.0, "bytes": 0, "outcome": ""}
            order.append(current)
            continue
        m = re.match(r"Module (\S+) (completed in|failed after|incomplete after) ([0-9.]+) s(?:, (\d+) bytes received from the device)?(.*)", msg)
        if m:
            mod = modules.setdefault(m.group(1), {"shell": [], "sync": [], "seconds": 0.0, "bytes": 0, "outcome": ""})
            mod["seconds"] = float(m.group(3))
            mod["bytes"] = int(m.group(4) or 0)
            mod["outcome"] = m.group(2).split()[0] + m.group(5)
            continue
        m = re.match(r"\[#\d+\] shell: (.*)", msg)
        if m:
            modules[current]["shell"].append(m.group(1))
            continue
        m = re.match(r"\[#\d+\] sync (pull|pull folder|stat|list|push): (.*)", msg)
        if m:
            modules[current]["sync"].append(m.group(1) + " " + m.group(2))
    return order, modules


def table(order, modules):
    rows = ["| module | shell | sync | seconds | bytes | outcome |", "|---|---|---|---|---|---|"]
    for name in order:
        m = modules[name]
        rows.append("| %s | %d | %d | %.1f | %d | %s |" % (name, len(m["shell"]), len(m["sync"]), m["seconds"], m["bytes"], m["outcome"]))
    return "\n".join(rows)


def check_no_writes(modules):
    bad = []
    for name, m in modules.items():
        for cmd in m["shell"]:
            if any(a.match(cmd) for a in ALLOWED):
                continue
            for pattern, why in WRITES:
                if re.search(pattern, cmd):
                    bad.append("%s: %s: %s" % (name, why, cmd))
                    break
        bad += ["%s: sync push: %s" % (name, s) for s in m["sync"] if s.startswith("push ")]
    if bad:
        raise AssertionError("commands that write on the target:\n  " + "\n  ".join(bad))
    print("no-writes OK: %d shell commands, none writes on the target" % sum(len(m["shell"]) for m in modules.values()), flush=True)


def check_budget(modules, non_system):
    shell = modules.get("packages", {}).get("shell", [])
    # pm dump is not a fallback: the collector runs it for a package whose manifest has no version.
    per_apk = [c for c in shell if re.match(r"(unzip -[lp] |md5sum |sha1sum |service call |tail -c )", c)]
    batches = [c for c in shell if "==APK " in c]
    if non_system and not batches:
        raise AssertionError("no APK batch command in the packages module; commands: %s" % shell)
    # Discovery of the getPackageInfo ordinal is the one per-package call a clean run makes.
    probes = [c for c in per_apk if not c.startswith("service call ")]
    if probes:
        raise AssertionError("per-APK commands in a clean run (the batch degraded):\n  " + "\n  ".join(probes))
    # Lists and flag passes, pm path batches of 50, two execs per batch of 20, getprop and ordinal probes.
    allowed = 8 + math.ceil(non_system / 50) + 2 * math.ceil(non_system / 20) + 12
    if len(shell) > allowed:
        raise AssertionError("packages used %d shell commands for %d non-system packages, budget %d" % (len(shell), non_system, allowed))
    print("budget OK: packages used %d shell commands for %d non-system packages (budget %d, %d batches)"
          % (len(shell), non_system, allowed, len(batches)), flush=True)




def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("archive")
    ap.add_argument("passphrase")
    ap.add_argument("--no-writes", action="store_true")
    ap.add_argument("--budget", action="store_true")
    args = ap.parse_args()
    z = load(args.archive, args.passphrase)
    log_text = z.read("command.log").decode("utf-8", "replace")
    order, modules = parse(log_text)
    text = table(order, modules)
    print(text, flush=True)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write("### command.log of %s\n\n%s\n\n" % (os.path.basename(args.archive), text))
    if args.no_writes:
        check_no_writes(modules)
    if args.budget:
        records = json.loads(z.read("packages.json"))
        check_budget(modules, sum(1 for r in records if not r.get("system")))


if __name__ == "__main__":
    try:
        main()
    except AssertionError as e:
        print("FAIL: %s" % e, file=sys.stderr, flush=True)
        sys.exit(1)
