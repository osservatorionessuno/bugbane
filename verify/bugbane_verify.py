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
proof commits to the commitment and is pending or anchored in a Bitcoin block; the device
attestation chain carries the commitment as its challenge, verifies to Google's attestation
roots, and states the security level, boot state, patch level, model and the app build. The
evidence records themselves (RFC 4998) are checked for presence; validate them with BouncyCastle or EU DSS.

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

HERE = os.path.dirname(os.path.abspath(__file__))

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
    """The value every proof attests: the ERS root in ers-root.sha256, recomputed from the archive's
    data objects plus the attestation files, which join the group so the timestamps cover them."""
    d = proofs_dir(names)
    if d + "ers-root.sha256" not in names:
        report.skip("commitment", "no proofs in export")
        return None
    stated = z.read(d + "ers-root.sha256").decode().strip().lower()
    for n in ("attestation.json", "attestation.p7s", "attestation.pem", "identity.p7s", "identity.pem"):
        if d + n in names:
            objects[d + n] = sha256_entry(z, d + n)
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


ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"
SECURITY = {0: "software", 1: "TEE", 2: "StrongBox"}
BOOT = {0: "verified", 1: "self-signed OS", 2: "unverified", 3: "failed"}


def _tlvs(data):
    """(tag number, contents) of each DER element in `data`; tag numbers above 30 use the long form."""
    p = 0
    while p < len(data):
        first = data[p]; p += 1
        tag = first & 0x1F
        if tag == 0x1F:
            tag = 0
            while True:
                b = data[p]; p += 1
                tag = (tag << 7) | (b & 0x7F)
                if not b & 0x80:
                    break
        length = data[p]; p += 1
        if length & 0x80:
            n = length & 0x7F
            length = int.from_bytes(data[p:p + n], "big"); p += n
        yield tag, data[p:p + length]
        p += length


def attestation_info(chain_der):
    """The key attestation extension nearest the root, parsed per the Android schema: security
    level, challenge, root of trust, patch level, model, app packages and signer digests.
    The schema uses context tags above 30 that asn1crypto cannot load, so this walks the DER itself."""
    from asn1crypto import x509
    for der in reversed(chain_der):
        cert = x509.Certificate.load(der)
        ext = next((e for e in cert["tbs_certificate"]["extensions"] if e["extn_id"].dotted == ATTESTATION_OID), None)
        if ext is None:
            continue
        kd = [v for _, v in _tlvs(next(_tlvs(ext["extn_value"].native))[1])]
        # AuthorizationList entries are explicitly tagged: the contents are the inner element's DER.
        auth = lambda seq: {tag: next(_tlvs(inner))[1] for tag, inner in _tlvs(seq)}
        software, hardware = auth(kd[6]), auth(kd[7])
        field = lambda tag: hardware.get(tag, software.get(tag))
        rot = [v for _, v in _tlvs(field(704))] if field(704) is not None else None
        packages, digests = [], []
        if field(709) is not None:
            sets = [v for _, v in _tlvs(next(_tlvs(field(709)))[1])]  # OCTET STRING holding the AttestationApplicationId SEQUENCE
            packages = [tuple(v for _, v in _tlvs(pkg)) for _, pkg in _tlvs(sets[0])]
            packages = [(name.decode(), int.from_bytes(ver, "big")) for name, ver in packages]
            digests = [d.hex() for _, d in _tlvs(sets[1])]
        return {
            "security_level": int.from_bytes(kd[1], "big"),
            "challenge": kd[4].hex(),
            "boot_state": int.from_bytes(rot[2], "big") if rot else None,
            "locked": rot[1] != b"\x00" if rot else None,
            "os_patch_level": int.from_bytes(field(706), "big") if field(706) is not None else None,
            "model": field(717).decode() if field(717) is not None else None,
            "packages": packages,
            "signer_digests": digests,
        }
    return None


BUGBANE_PACKAGE = "org.osservatorionessuno.bugbane"
# SHA-256 of Bugbane's release signing certificates, as the attestation reports them.
BUGBANE_SIGNERS = {
    "8d301b7e49106b30011fe36d869ffd313ce8115a44f4c4abdfd48f8507b42c50": "Osservatorio Nessuno release key",
}


def _chain_from_pem(pem):
    import base64
    blocks = [b for b in pem.split("-----END CERTIFICATE-----") if "-----BEGIN CERTIFICATE-----" in b]
    return [base64.b64decode(b.split("-----BEGIN CERTIFICATE-----")[1].strip()) for b in blocks]


def _signed_and_chained(statement, signature, chain, attestation_roots):
    """(signature verifies with the chain's leaf and no other certificate, chain verifies to the roots, error text)."""
    with tempfile.TemporaryDirectory() as t:
        leaf = os.path.join(t, "leaf.pem"); open(leaf, "w").write(_pem(chain[0]))
        rest = os.path.join(t, "chain.pem"); open(rest, "w").write("".join(_pem(c) for c in chain[1:]))
        stmt = os.path.join(t, "statement.json"); open(stmt, "wb").write(statement)
        sig = os.path.join(t, "statement.p7s"); open(sig, "wb").write(signature)
        signed = subprocess.run(["openssl", "cms", "-verify", "-binary", "-inform", "DER", "-in", sig, "-content", stmt, "-certfile", leaf, "-noverify", "-out", os.devnull], capture_output=True, text=True)
        # Google keeps expired factory roots trusted, so validity periods are not checked.
        r = subprocess.run(["openssl", "verify", "-no_check_time", "-CAfile", attestation_roots, "-untrusted", rest, leaf], capture_output=True, text=True)
    chained = r.returncode == 0 and ": OK" in r.stdout
    return signed.returncode == 0, chained, (r.stderr.strip().splitlines() or ["?"])[-1][:120]


def check_attestation(z, names, archive_root, attestation_roots, report):
    """The statement and the two chains that vouch for it. `attestation`: a key minted for this
    acquisition, with the statement's SHA-256 as challenge, signed it; its chain verifies to a Google
    root, reports a hardware security level, and names Bugbane with a known release signer.
    `identity`: when the statement names an identity key, that key's chain verifies too, its
    fingerprint is the one named, and it signed the statement."""
    d = proofs_dir(names)
    if d + "attestation.pem" not in names:
        report.skip("attestation", "none in export")
        return
    if d + "attestation.json" not in names or d + "attestation.p7s" not in names:
        report.fail("attestation", "chain without a signed statement")
        return
    chain = _chain_from_pem(z.read(d + "attestation.pem").decode())
    try:
        info = attestation_info(chain)
    except Exception as e:
        report.fail("attestation", "extension does not parse: %s" % e)
        return
    if info is None:
        report.fail("attestation", "no key attestation extension in the chain")
        return
    statement = z.read(d + "attestation.json")
    try:
        claims = json.loads(statement)
    except ValueError:
        claims = {}
    if claims.get("archive_root") != archive_root:
        report.fail("attestation", "the statement names %s, not the archive root" % str(claims.get("archive_root"))[:16])
        return
    if info["challenge"] != hashlib.sha256(statement).hexdigest():
        report.fail("attestation", "the key was not minted for this statement: its challenge is not the statement's SHA-256")
        return
    patch = info["os_patch_level"]
    versions = dict(info["packages"])
    signers = [s for s in info["signer_digests"] if s in BUGBANE_SIGNERS]
    if BUGBANE_PACKAGE in versions and signers:
        build = "genuine Bugbane v%d (%s)" % (versions[BUGBANE_PACKAGE], BUGBANE_SIGNERS[signers[0]])
    elif BUGBANE_PACKAGE in versions:
        build = "Bugbane v%d from an UNKNOWN signer %s, not a release build" % (versions[BUGBANE_PACKAGE], (info["signer_digests"] or ["?"])[0][:16])
    else:
        build = "UNKNOWN app %s" % (", ".join("%s v%d" % p for p in info["packages"]) or "?")
    summary = "%s %s key, boot %s, bootloader %s, patch %s, model %s; %s" % (
        SECURITY.get(info["security_level"], "?"), key_kind(chain[0]), BOOT.get(info["boot_state"], "?"), "locked" if info["locked"] else "unlocked",
        "%d-%02d" % (patch // 100, patch % 100) if patch else "?", info["model"] or "?", build)
    if not shutil.which("openssl"):
        report.skip("attestation", summary + "; signature and chain not checked (openssl not on PATH)")
        return
    signed, chained, err = _signed_and_chained(statement, z.read(d + "attestation.p7s"), chain, attestation_roots)
    if not signed:
        report.fail("attestation", summary + "; the statement is not signed by the attested key")
    elif not chained:
        report.fail("attestation", summary + "; chain does not verify to the anchors: " + err)
    elif info["security_level"] == 0:
        report.fail("attestation", summary + "; chain verifies to the anchors but the key is software only, which proves nothing about the hardware")
    elif BUGBANE_PACKAGE not in versions or not signers:
        report.fail("attestation", summary + "; the signing app is not a Bugbane release")
    else:
        report.ok("attestation", summary + "; key minted for this statement, which it signed; chain verifies to the Google attestation root")

    identity = claims.get("identity")
    if not identity:
        return
    if d + "identity.pem" not in names or d + "identity.p7s" not in names:
        report.fail("identity", "the statement names identity key %s but the export has no identity chain or signature" % identity[:16])
        return
    ichain = _chain_from_pem(z.read(d + "identity.pem").decode())
    fingerprint = hashlib.sha256(x509_public_key(ichain[0])).hexdigest()
    if fingerprint != identity:
        report.fail("identity", "the identity chain's key is %s, not the %s the statement names" % (fingerprint[:16], identity[:16]))
        return
    try:
        iinfo = attestation_info(ichain)
    except Exception:
        iinfo = None
    signed, chained, err = _signed_and_chained(statement, z.read(d + "identity.p7s"), ichain, attestation_roots)
    if not signed:
        report.fail("identity", "key %s did not sign the statement" % identity[:16])
    elif not chained:
        report.fail("identity", "key %s: chain does not verify to the anchors: %s" % (identity[:16], err))
    elif iinfo is None or iinfo["security_level"] == 0:
        report.fail("identity", "key %s is not in secure hardware" % identity[:16])
    else:
        report.ok("identity", "%s key %s signed the statement; the same key on every acquisition from this phone and app install" % (key_kind(ichain[0]), identity[:16]))


def x509_public_key(der):
    """The SubjectPublicKeyInfo of a certificate, DER."""
    from asn1crypto import x509
    return x509.Certificate.load(der)["tbs_certificate"]["subject_public_key_info"].dump()


def key_kind(der):
    """'P-256', 'P-384', 'RSA-3072'... for a certificate's key."""
    from asn1crypto import x509
    spki = x509.Certificate.load(der)["tbs_certificate"]["subject_public_key_info"]
    algo = spki["algorithm"]["algorithm"].native
    if algo == "rsa":
        return "RSA-%d" % spki["public_key"].parsed["modulus"].native.bit_length()
    if algo == "ec":
        return {"secp256r1": "P-256", "secp384r1": "P-384", "secp521r1": "P-521"}.get(spki["algorithm"]["parameters"].native, "EC")
    return algo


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


def verify_export(path, passphrase="", ca_file=None, trusted_lists=(), lotl=None, attestation_roots=None):
    """Library entry point: returns a Report; `report.failed` says whether anything failed."""
    report = Report()
    try:
        z = zipfile.ZipFile(io.BytesIO(decrypt(path, passphrase)))
    except Exception:
        # No exception text here: it comes from a call that saw the passphrase.
        report.fail("decrypt", "cannot decrypt or open the export: wrong passphrase, or not an age file holding a ZIP")
        return report
    run_checks(z, ca_file, list(trusted_lists), lotl, attestation_roots or os.path.join(HERE, "fixtures", "attestation-roots.pem"), report)
    return report


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("export", help="acquisition-*.zip.age (or an already decrypted .zip)")
    ap.add_argument("--passphrase", help="export passphrase; without it an age file prompts for it (keeps it out of shell history and the process list)")
    ap.add_argument("--ca-file", help="PEM bundle of roots for webpki tokens (default: certifi)")
    ap.add_argument("--trusted-list", action="append", default=[], help="national trusted list XML, repeatable; needed for eidas tokens")
    ap.add_argument("--lotl", help="the EU list of lists XML, to check each trusted list's signer against it")
    ap.add_argument("--attestation-roots", help="PEM bundle of Android key attestation roots (default: Google's, bundled)")
    ap.add_argument("--json", action="store_true", help="machine-readable report")
    args = ap.parse_args()
    passphrase = args.passphrase
    if passphrase is None and open(args.export, "rb").read(21) == b"age-encryption.org/v1":
        import getpass
        passphrase = getpass.getpass("export passphrase: ")
    report = verify_export(args.export, passphrase or "", args.ca_file, args.trusted_list, args.lotl, args.attestation_roots)
    return finish(report, args)


ARCHIVE_FORMAT = 2


def check_format(z, names, report):
    """The archive format number in acquisition.json: 1 is an archive from before the evidence
    seal (artifacts only), 2 is the layout this verifier implements, anything newer is refused."""
    fmt = 1
    if "acquisition.json" in names:
        try:
            fmt = int(json.loads(z.read("acquisition.json")).get("format_version", 1))
        except (ValueError, TypeError):
            report.fail("format", "acquisition.json does not parse")
            return None
    if fmt > ARCHIVE_FORMAT:
        report.fail("format", "archive format %d is newer than this verifier (format %d); update it" % (fmt, ARCHIVE_FORMAT))
        return None
    if fmt < ARCHIVE_FORMAT:
        report.skip("format", "archive format %d, from before the evidence seal: artifacts checked, no proofs expected" % fmt)
    else:
        report.ok("format", "archive format %d" % fmt)
    return fmt


def run_checks(z, ca_file, trusted_lists, lotl, attestation_roots, report):
    names = set(z.namelist())
    fmt = check_format(z, names, report)
    if fmt is None:
        return
    trusted_lists = check_trusted_lists(trusted_lists, lotl, report)
    objects = check_artifacts(z, names, report)
    if objects and fmt == ARCHIVE_FORMAT:
        archive_root = ers_root(objects.values())
        digest = check_commitment(z, names, objects, report)
        check_container(z, names, objects, report)
        if digest:
            check_tokens(z, names, digest, ca_file, trusted_lists, report)
            check_ots(z, names, digest, report)
            check_attestation(z, names, archive_root, attestation_roots, report)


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
