#!/usr/bin/env python3
"""Verify a Bugbane export offline: artifacts against hashes.csv, and the timestamp proofs
against the manifest digest they attest.

    bugbane_verify.py acquisition-XXXX.zip.age [--ca-file roots.pem]
                      [--trusted-list BE.xml --trusted-list ES.xml] [--json]

The passphrase is asked for without echo; --passphrase "..." passes it instead, for scripts.
The decrypted archive stays in memory; temporary files hold certificates and tokens only.

Checks, in order: every artifact listed in hashes.csv is present with the listed sha256;
the commitment (META-INF/evidence/ers-root.sha256, the RFC 4998 hash-tree root over every
artifact, the manifest and the index) matches the archive;
the ASiC-E container and its evidence-record manifests are consistent; each RFC 3161 token
was granted over the commitment and, with openssl available, its signature verifies: for
webpki tokens chaining to --ca-file (defaults to certifi's Mozilla bundle), for eIDAS tokens
with the signer as anchor, that signer being a granted qualified time-stamp service at the
token's time on a given --trusted-list; the OpenTimestamps
proof commits to the commitment and is pending or anchored in a Bitcoin block. The evidence
records themselves (RFC 4998) are checked for presence; validate them with BouncyCastle or EU DSS.

Exit status 0 when nothing failed (skipped checks are reported, not counted as failures).
Needs: pyrage, asn1crypto. Optional: openssl on PATH, certifi, opentimestamps-client.
"""

import argparse
import csv
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from datetime import datetime, timezone

OTS_HEADER = b"\x00OpenTimestamps\x00\x00Proof\x00\xbf\x89\xe2\xe8\x84\xe8\x92\x94\x01\x08"
TSL_NS = "{http://uri.etsi.org/02231/v2#}"


class Report:
    def __init__(self):
        self.items = []

    def add(self, check, status, detail=""):
        self.items.append({"check": check, "status": status, "detail": detail})

    def ok(self, check, detail=""): self.add(check, "ok", detail)
    def warn(self, check, detail=""): self.add(check, "warn", detail)
    def fail(self, check, detail=""): self.add(check, "FAIL", detail)
    def skip(self, check, detail=""): self.add(check, "skipped", detail)

    @property
    def failed(self):
        return any(i["status"] == "FAIL" for i in self.items)


def decrypt(path, passphrase):
    data = open(path, "rb").read()
    if data.startswith(b"age-encryption.org/v1"):
        import pyrage
        return pyrage.passphrase.decrypt(data, passphrase)
    return data


def sha256_entry(z, name):
    h = hashlib.sha256()
    with z.open(name) as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_artifacts(z, names, report):
    """Returns the data objects as {name: sha256 hex}: every manifest entry (listed digest, verified), the manifest, the index."""
    if "hashes.csv" not in names:
        report.fail("hashes.csv", "missing")
        return None
    manifest = z.read("hashes.csv")
    objects = {}
    ok = missing = mismatch = 0
    for row in csv.reader(io.StringIO(manifest.decode("utf-8"))):
        if len(row) != 2:
            continue
        name, digest = row
        objects[name] = digest.lower()
        if name not in names:
            missing += 1
            continue
        if sha256_entry(z, name) == digest.lower():
            ok += 1
        else:
            mismatch += 1
    detail = "%d artifacts match" % ok + (", %d missing" % missing if missing else "") + (", %d MISMATCH" % mismatch if mismatch else "")
    truncated = []
    if "acquisition.json" in names:
        try:
            truncated = json.loads(z.read("acquisition.json")).get("truncated_artifacts") or []
        except ValueError:
            pass
    if truncated:
        # Cut short by the phone's free-space reserve; listed and covered as stored, so not an integrity failure.
        detail += ", %d truncated by the phone (as stored, named in acquisition.json)" % len(truncated)
    (report.fail if (missing or mismatch) else report.ok)("artifacts vs hashes.csv", detail)
    objects["hashes.csv"] = hashlib.sha256(manifest).hexdigest()
    if "acquisition.json" in names:
        objects["acquisition.json"] = sha256_entry(z, "acquisition.json")
    return objects


def ers_root(digests):
    """RFC 4998 root for the archive's data objects as one data group: the sha256 of the sorted
    sha256 digests concatenated (a single object is its own root)."""
    leaves = sorted(bytes.fromhex(d) for d in digests)
    return leaves[0].hex() if len(leaves) == 1 else hashlib.sha256(b"".join(leaves)).hexdigest()


def proofs_dir(names):
    return "META-INF/evidence/"


def check_commitment(z, names, objects, report):
    """The value every proof attests: the ERS root in ers-root.sha256, recomputed from the archive."""
    d = proofs_dir(names)
    if d + "ers-root.sha256" not in names:
        report.skip("commitment", "no proofs in export")
        return None
    stated = z.read(d + "ers-root.sha256").decode().strip().lower()
    root = ers_root(objects.values())
    if stated == root:
        report.ok("commitment", "RFC 4998 root over %d data objects = %s" % (len(objects), root))
    else:
        report.fail("commitment", "ers-root.sha256 is %s, the archive's data objects give %s" % (stated[:16], root[:16]))
    return stated


def check_container(z, names, objects, report):
    """ASiC-E conventions: mimetype first, and every evidence-record manifest names existing objects with the right digests and an existing record."""
    first = z.namelist()[0] if z.namelist() else None
    if first == "mimetype" and z.read("mimetype").strip() == b"application/vnd.etsi.asic-e+zip":
        report.ok("container", "ASiC-E: mimetype is the first entry")
    else:
        report.fail("container", "mimetype is not the first entry")
    import xml.etree.ElementTree as ET
    import base64
    A = "{http://uri.etsi.org/02918/v1.2.1#}"
    D = "{http://www.w3.org/2000/09/xmldsig#}"
    for name in sorted(n for n in names if n.startswith("META-INF/ASiCEvidenceRecordManifest")):
        label = name.split("/", 1)[1]
        root = ET.fromstring(z.read(name))
        sig = root.find(A + "SigReference")
        if sig is None or sig.get("URI") not in names:
            report.fail(label, "names a missing evidence record")
            continue
        bad = []
        n = 0
        for ref in root.iter(A + "DataObjectReference"):
            n += 1
            uri = ref.get("URI")
            want = base64.b64decode(ref.findtext(D + "DigestValue") or "").hex()
            have = objects.get(uri) if uri in objects else (sha256_entry(z, uri) if uri in names else None)
            if have != want:
                bad.append(uri)
        if bad:
            report.fail(label, "digest mismatch for %s" % ", ".join(bad[:3]))
        else:
            report.ok(label, "%d data objects match; record %s present (validate it with BouncyCastle or EU DSS)" % (n, sig.get("URI").split("/")[-1]))


LOTL_SIGNERS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", "lotl-signers.pem")
DS_NS = "{http://www.w3.org/2000/09/xmldsig#}"


def _pem_certs(text):
    """DER of every certificate in a PEM bundle."""
    import base64
    return [base64.b64decode(b.split("-----BEGIN CERTIFICATE-----")[1].strip())
            for b in text.split("-----END CERTIFICATE-----") if "-----BEGIN CERTIFICATE-----" in b]


def check_trusted_lists(paths, lotl, report):
    """Verify each list's enveloped XMLDSig with the certificate it embeds, then check that signer
    against the list of lists (`lotl`), whose own signer must be one of the certificates the EU
    publishes in the Official Journal (pinned in fixtures/lotl-signers.pem). Returns the paths
    whose signature verified; without signxml every path is returned and the check is skipped."""
    import base64
    if not paths:
        return []
    try:
        from lxml import etree
        from signxml import XMLVerifier
    except ImportError:
        report.skip("trusted lists", "signatures not verified: install signxml")
        return list(paths)

    def signed_by(path):
        data = open(path, "rb").read()
        root = etree.fromstring(data)
        der = base64.b64decode(root.find(DS_NS + "Signature").find(".//" + DS_NS + "X509Certificate").text)
        XMLVerifier().verify(data, x509_cert=_pem(der), expect_references=None)
        return root, hashlib.sha256(der).hexdigest()

    pointers = None
    if lotl:
        try:
            root, signer = signed_by(lotl)
            pinned = {hashlib.sha256(c).hexdigest() for c in _pem_certs(open(LOTL_SIGNERS).read())}
            if signer in pinned:
                report.ok("list of lists", "signature verifies with a signer published in the Official Journal")
                pointers = {}
                for p in root.iter(TSL_NS + "OtherTSLPointer"):
                    territory = p.findtext(".//" + TSL_NS + "SchemeTerritory")
                    pointers.setdefault(territory, set()).update(hashlib.sha256(base64.b64decode(c.text)).hexdigest() for c in p.iter(TSL_NS + "X509Certificate"))
            else:
                report.fail("list of lists", "signed by %s, not a signer published in the Official Journal" % signer[:16])
        except Exception as e:
            report.fail("list of lists", "signature does not verify: %s" % str(e)[:120])
    good = []
    for path in paths:
        label = "trusted list " + os.path.basename(path)
        try:
            root, signer = signed_by(path)
        except Exception as e:
            report.fail(label, "signature does not verify: %s" % str(e)[:120])
            continue
        territory = root.findtext(".//" + TSL_NS + "SchemeTerritory") or "?"
        if pointers is None:
            report.ok(label, "%s: signature verifies with its embedded certificate %s; pass --lotl to check that signer against the list of lists" % (territory, signer[:16]))
        elif signer in pointers.get(territory, ()):
            report.ok(label, "%s: signature verifies with a signer the list of lists names for %s" % (territory, territory))
        else:
            report.fail(label, "%s: signed by %s, which the list of lists does not name for %s" % (territory, signer[:16], territory))
            continue
        good.append(path)
    return good


def load_trusted_lists(paths):
    """sha256(cert DER) -> list of (status, since datetime, territory, service name), newest first."""
    import base64
    import xml.etree.ElementTree as ET
    units = {}
    for path in paths:
        root = ET.parse(path).getroot()
        territory = root.findtext(".//%sSchemeTerritory" % TSL_NS) or os.path.basename(path)
        for tsp in root.iter(TSL_NS + "TrustServiceProvider"):
            for svc in tsp.iter(TSL_NS + "TSPService"):
                for info in [svc.find(TSL_NS + "ServiceInformation")] + list(svc.iter(TSL_NS + "ServiceHistoryInstance")):
                    if info is None or not info.findtext(TSL_NS + "ServiceTypeIdentifier", "").endswith("/TSA/QTST"):
                        continue
                    status = info.findtext(TSL_NS + "ServiceStatus", "").rsplit("/", 1)[-1]
                    since = info.findtext(TSL_NS + "StatusStartingTime", "")
                    name = (info.findtext("%sServiceName/%sName" % (TSL_NS, TSL_NS)) or "?").strip()
                    try:
                        when = datetime.fromisoformat(since.replace("Z", "+00:00"))
                    except ValueError:
                        continue
                    for c in info.iter(TSL_NS + "X509Certificate"):
                        units.setdefault(hashlib.sha256(base64.b64decode(c.text)).hexdigest(), []).append((status, when, territory, name))
    for entries in units.values():
        entries.sort(key=lambda e: e[1], reverse=True)
    return units


def qualified_at(units, fingerprint, when):
    """The (territory, service, since) entry in effect at `when` if its status was granted, else None."""
    for status, since, territory, name in units.get(fingerprint, []):
        if since <= when:
            return (territory, name, since) if status == "granted" else None
    return None


def parse_token(der):
    from asn1crypto import tsp
    resp = tsp.TimeStampResp.load(der)
    status = resp["status"]["status"].native
    token = resp["time_stamp_token"]
    signed = token["content"]
    info = signed["encap_content_info"]["content"].parsed
    imprint = info["message_imprint"]
    sid = signed["signer_infos"][0]["sid"]
    signer = issuer = None
    certs = signed["certificates"] if signed["certificates"].native else []
    if sid.name == "issuer_and_serial_number":
        for c in certs:
            cert = c.chosen
            if cert.serial_number == sid.chosen["serial_number"].native and cert.issuer == sid.chosen["issuer"]:
                signer = cert
        if signer is not None:
            for c in certs:
                if c.chosen.subject == signer.issuer and c.chosen is not signer:
                    issuer = c.chosen
    return {
        "status": status,
        "algorithm": imprint["hash_algorithm"]["algorithm"].native,
        "digest": imprint["hashed_message"].native.hex(),
        "time": info["gen_time"].native,
        "policy": info["policy"].native,
        "signer_cn": signer.subject.native.get("common_name") if signer else None,
        "signer_sha256": hashlib.sha256(signer.dump()).hexdigest() if signer else None,
        "signer_der": signer.dump() if signer else None,
        "issuer_der": issuer.dump() if issuer else None,
        "serial": signer.serial_number if signer else None,
    }


def openssl_verify(der, digest, ca_file, partial_chain=False):
    """`openssl ts -verify` of the token's signature over `digest`, chaining to `ca_file`; with
    `partial_chain` the anchor may be the signer itself (an eIDAS signer taken from a trusted list)."""
    if not shutil.which("openssl"):
        return None, "openssl not on PATH"
    with tempfile.NamedTemporaryFile(suffix=".tsr", delete=False) as f:
        f.write(der)
    try:
        cmd = ["openssl", "ts", "-verify", "-digest", digest, "-sha256", "-in", f.name, "-CAfile", ca_file]
        if partial_chain:
            cmd.append("-partial_chain")
        r = subprocess.run(cmd, capture_output=True, text=True)
    finally:
        os.unlink(f.name)
    if "Verification: OK" in r.stdout:
        return True, "signature verifies" + ("" if partial_chain else " and chains to %s" % os.path.basename(ca_file))
    return False, (r.stderr.strip().splitlines() or ["openssl ts -verify failed"])[-1][:160]


def check_tokens(z, names, digest, ca_file, trusted_lists, report):
    units = load_trusted_lists(trusted_lists) if trusted_lists else None
    d = proofs_dir(names)
    tokens = sorted(n for n in names if n.startswith(d) and n.endswith(".tsr"))
    if not tokens:
        report.skip("rfc3161 tokens", "none in export")
    for name in tokens:
        label = name.rsplit("/", 1)[1]
        pool = label.split(".")[-2] if label.count(".") >= 2 else "?"
        der = z.read(name)
        try:
            t = parse_token(der)
        except Exception as e:
            report.fail(label, "unparseable: %s" % e)
            continue
        when = t["time"].strftime("%Y-%m-%d %H:%M:%S UTC")
        if t["status"] not in ("granted", "granted_with_mods"):
            report.fail(label, "status %s" % t["status"])
            continue
        if t["algorithm"] != "sha256" or t["digest"] != digest:
            report.fail(label, "imprint %s:%s is not the commitment" % (t["algorithm"], t["digest"][:16]))
            continue
        base = "%s at %s, over the commitment" % (t["signer_cn"] or "unknown signer", when)
        revocation_lines(z, names, name, t, report)
        if pool == "eidas":
            if units is None:
                report.skip(label, base + "; qualified status not checked (no --trusted-list)")
                continue
            q = qualified_at(units, t["signer_sha256"], t["time"])
            if not q:
                report.fail(label, base + "; signer was not a granted qualified time-stamp service at that time on the given lists")
                continue
            # The listed signer is the trust anchor; the token must carry its signature.
            with tempfile.NamedTemporaryFile(suffix=".pem", delete=False, mode="w") as f:
                f.write(_pem(t["signer_der"]))
            try:
                ok, detail = openssl_verify(der, digest, f.name, partial_chain=True)
            finally:
                os.unlink(f.name)
            territory, svc, since = q
            qualified = "qualified: %s listed '%s' as granted at that time (since %s)" % (territory, svc, since.date())
            if ok is None:
                report.skip(label, base + "; " + qualified + "; " + detail)
            elif ok:
                report.ok(label, base + "; " + detail + "; " + qualified)
            else:
                report.fail(label, base + "; " + detail)
        else:
            ca = ca_file or default_ca_file()
            if not ca:
                report.skip(label, base + "; chain not checked (no --ca-file and no certifi)")
                continue
            ok, detail = openssl_verify(der, digest, ca)
            if ok is None:
                report.skip(label, base + "; " + detail)
            elif ok:
                report.ok(label, base + "; " + detail)
            else:
                report.fail(label, base + "; " + detail)


def _pem(der):
    import base64
    return "-----BEGIN CERTIFICATE-----\n" + base64.encodebytes(der).decode() + "-----END CERTIFICATE-----\n"


def revocation_lines(z, names, token_name, token, report):
    """Evaluate the revocation data collected for the signer (level 0) with openssl: a verified CRL
    listing the signer, or a verified OCSP 'revoked', fails the token if dated before its time and
    is reported otherwise. Higher levels are listed with their dates only."""
    from asn1crypto import crl as asn1crl, ocsp as asn1ocsp
    base = token_name[:-len(".tsr")]
    label = base.rsplit("/", 1)[-1] + " revocation"
    found, revoked = [], None
    with tempfile.TemporaryDirectory() as d:
        issuer = signer = None
        if token.get("signer_der") and token.get("issuer_der"):
            signer = os.path.join(d, "signer.pem"); open(signer, "w").write(_pem(token["signer_der"]))
            issuer = os.path.join(d, "issuer.pem"); open(issuer, "w").write(_pem(token["issuer_der"]))
        for name in sorted(n for n in names if n.startswith(base + ".L") and (n.endswith(".crl") or n.endswith(".ocsp"))):
            level = name[len(base) + 2:].split(".")[0]
            data = z.read(name)
            path = os.path.join(d, name.rsplit("/", 1)[-1]); open(path, "wb").write(data)
            try:
                if name.endswith(".crl"):
                    when = asn1crl.CertificateList.load(data)["tbs_cert_list"]["this_update"].native
                    note = "L%s CRL %s" % (level, when.strftime("%Y-%m-%d"))
                    if level == "0" and issuer and shutil.which("openssl"):
                        r = subprocess.run(["openssl", "crl", "-inform", "DER", "-in", path, "-CAfile", issuer, "-noout"], capture_output=True, text=True)
                        if "verify OK" in r.stderr + r.stdout:
                            serial = token["serial"]
                            for entry in asn1crl.CertificateList.load(data)["tbs_cert_list"]["revoked_certificates"]:
                                if entry["user_certificate"].native == serial:
                                    revoked = entry["revocation_date"].native
                                    note += " lists the signer, revoked %s" % revoked.strftime("%Y-%m-%d")
                            note += " (verified)" if revoked is None else ""
                        else:
                            note += " (signature not verified)"
                else:
                    resp = asn1ocsp.OCSPResponse.load(data)
                    basic = resp["response_bytes"]["response"].parsed
                    single = basic["tbs_response_data"]["responses"][0]
                    status = single["cert_status"].name
                    when = basic["tbs_response_data"]["produced_at"].native
                    note = "L%s OCSP %s %s" % (level, status, when.strftime("%Y-%m-%d"))
                    if level == "0" and issuer and signer and shutil.which("openssl"):
                        r = subprocess.run(["openssl", "ocsp", "-respin", path, "-issuer", issuer, "-cert", signer, "-CAfile", issuer, "-no_nonce"], capture_output=True, text=True)
                        out = r.stdout + r.stderr
                        if "Response verify OK" in out:
                            if status == "revoked":
                                revoked = single["cert_status"].chosen["revocation_time"].native
                            note += " (verified)"
                        else:
                            note += " (signature not verified)"
                found.append(note)
            except Exception as e:
                found.append("L%s %s unparseable" % (level, name.rsplit(".", 1)[1]))
    if not found:
        return
    if revoked is not None and revoked <= token["time"]:
        report.fail(label, "signer revoked on %s, before the token: " % revoked.strftime("%Y-%m-%d") + "; ".join(found))
    elif revoked is not None:
        report.warn(label, "signer revoked on %s, after the token; the token holds only with the other proofs: " % revoked.strftime("%Y-%m-%d") + "; ".join(found))
    else:
        report.ok(label, "; ".join(found))


def default_ca_file():
    try:
        import certifi
        return certifi.where()
    except ImportError:
        return None


def check_ots(z, names, digest, report):
    d = proofs_dir(names)
    proofs = sorted(n for n in names if n.startswith(d) and n.endswith(".ots"))
    if not proofs:
        report.skip("opentimestamps", "none in export")
    for name in proofs:
        label = name.rsplit("/", 1)[1]
        data = z.read(name)
        if not data.startswith(OTS_HEADER) or data[len(OTS_HEADER):len(OTS_HEADER) + 32].hex() != digest:
            report.fail(label, "proof does not commit to the commitment")
            continue
        try:
            from opentimestamps.core.timestamp import DetachedTimestampFile
            from opentimestamps.core.serialize import BytesDeserializationContext
            from opentimestamps.core.notary import BitcoinBlockHeaderAttestation, PendingAttestation
        except ImportError:
            report.ok(label, "commits to the digest; install opentimestamps-client to read attestations")
            continue
        try:
            dtf = DetachedTimestampFile.deserialize(BytesDeserializationContext(data))
            atts = [a for _, a in dtf.timestamp.all_attestations()]
            blocks = [a.height for a in atts if isinstance(a, BitcoinBlockHeaderAttestation)]
            pending = [a.uri for a in atts if isinstance(a, PendingAttestation)]
            if blocks:
                report.ok(label, "anchored in Bitcoin block %s (confirm the block header with any node or explorer)" % ", ".join(map(str, blocks)))
            else:
                report.ok(label, "commits to the digest; pending at %s (run `ots upgrade` once anchored)" % ", ".join(pending))
        except Exception as e:
            report.fail(label, "commits to the digest but does not parse as an OpenTimestamps proof: %s" % e)


def verify_export(path, passphrase="", ca_file=None, trusted_lists=(), lotl=None):
    """Library entry point: returns a Report; `report.failed` says whether anything failed."""
    report = Report()
    try:
        z = zipfile.ZipFile(io.BytesIO(decrypt(path, passphrase)))
    except Exception:
        # No exception text here: it comes from a call that saw the passphrase.
        report.fail("decrypt", "cannot decrypt or open the export: wrong passphrase, or not an age file holding a ZIP")
        return report
    run_checks(z, ca_file, list(trusted_lists), lotl, report)
    return report


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("export", help="acquisition-*.zip.age (or an already decrypted .zip)")
    ap.add_argument("--passphrase", help="export passphrase; without it an age file prompts for it (keeps it out of shell history and the process list)")
    ap.add_argument("--ca-file", help="PEM bundle of roots for webpki tokens (default: certifi)")
    ap.add_argument("--trusted-list", action="append", default=[], help="national trusted list XML, repeatable; needed for eidas tokens")
    ap.add_argument("--lotl", help="the EU list of lists XML, to check each trusted list's signer against it")
    ap.add_argument("--json", action="store_true", help="machine-readable report")
    args = ap.parse_args()
    passphrase = args.passphrase
    if passphrase is None and open(args.export, "rb").read(21) == b"age-encryption.org/v1":
        import getpass
        passphrase = getpass.getpass("export passphrase: ")
    report = verify_export(args.export, passphrase or "", args.ca_file, args.trusted_list, args.lotl)
    return finish(report, args)


def run_checks(z, ca_file, trusted_lists, lotl, report):
    names = set(z.namelist())
    trusted_lists = check_trusted_lists(trusted_lists, lotl, report)
    objects = check_artifacts(z, names, report)
    if objects:
        digest = check_commitment(z, names, objects, report)
        check_container(z, names, objects, report)
        if digest:
            check_tokens(z, names, digest, ca_file, trusted_lists, report)
            check_ots(z, names, digest, report)


def finish(report, args):
    if args.json:
        print(json.dumps({"checked": datetime.now(timezone.utc).isoformat(), "failed": report.failed, "items": report.items}, indent=1))
    else:
        for i in report.items:
            print("%-8s %-32s %s" % (i["status"], i["check"], i["detail"]))
        print("RESULT:", "FAILED" if report.failed else "ok")
    return 1 if report.failed else 0


if __name__ == "__main__":
    sys.exit(main())
