"""pytest for the verifier: run `pytest verify/`. Needs openssl on PATH for the signature cases."""
import base64
import hashlib
import io
import os
import zipfile

import pytest

import bugbane_verify as v

HERE = os.path.dirname(__file__)
IMPRINT = "6af4bb1a7795438f4174d4e91cd8dcc5cacb8be24549d2e6a8b9012bec821b62"  # the fixture token's imprint


def fixture(name):
    return open(os.path.join(HERE, "fixtures", name), "rb").read()


def test_ers_root_matches_the_app():
    h = lambda s: hashlib.sha256(s).hexdigest()
    # Same vector as EvidenceTest in the app: one data group, sha256 of the sorted digests.
    assert v.ers_root([h(b"a"), h(b"b"), h(b"c")]) == "46c4cf3be906323205e07cbafdad7e8927571191219c9e48b052ddc906d44495"
    assert v.ers_root([h(b"a")]) == h(b"a")


def test_parse_token_reads_the_fixture():
    t = v.parse_token(fixture("digicert.tsr"))
    assert t["status"] == "granted" and t["algorithm"] == "sha256" and t["digest"] == IMPRINT
    assert t["signer_cn"].startswith("DigiCert SHA256 RSA4096 Timestamp Responder")
    assert t["issuer_der"] and t["serial"] > 0


def test_qualified_at_follows_the_status_timeline():
    from datetime import datetime, timezone
    d = lambda s: datetime.fromisoformat(s).replace(tzinfo=timezone.utc)
    units = {"fp": [("withdrawn", d("2025-01-01"), "ES", "unit"), ("granted", d("2020-01-01"), "ES", "unit")]}
    assert v.qualified_at(units, "fp", d("2022-06-01")) == ("ES", "unit", d("2020-01-01"))
    assert v.qualified_at(units, "fp", d("2025-06-01")) is None
    assert v.qualified_at(units, "fp", d("2019-06-01")) is None
    assert v.qualified_at(units, "other", d("2022-06-01")) is None


def trusted_list_for(signer_der, path):
    """A minimal national list declaring the token's signer as a granted qualified time-stamp unit."""
    xml = """<?xml version="1.0"?>
<TrustServiceStatusList xmlns="http://uri.etsi.org/02231/v2#"><SchemeInformation><SchemeTerritory>XX</SchemeTerritory></SchemeInformation>
<TrustServiceProviderList><TrustServiceProvider><TSPInformation><TSPName><Name>Test TSP</Name></TSPName></TSPInformation>
<TSPServices><TSPService><ServiceInformation>
<ServiceTypeIdentifier>http://uri.etsi.org/TrstSvc/Svctype/TSA/QTST</ServiceTypeIdentifier>
<ServiceName><Name>TSU test</Name></ServiceName>
<ServiceDigitalIdentity><DigitalId><X509Certificate>%s</X509Certificate></DigitalId></ServiceDigitalIdentity>
<ServiceStatus>http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted</ServiceStatus>
<StatusStartingTime>2020-01-01T00:00:00Z</StatusStartingTime>
</ServiceInformation></TSPService></TSPServices></TrustServiceProvider></TrustServiceProviderList></TrustServiceStatusList>
""" % base64.b64encode(signer_der).decode()
    open(path, "w").write(xml)
    return path


def export_with(token):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("META-INF/evidence/fake.eidas.tsr", token)
    return zipfile.ZipFile(io.BytesIO(buf.getvalue()))


def test_eidas_token_needs_a_valid_signature_not_just_a_listed_signer(tmp_path):
    token = fixture("digicert.tsr")
    tl = trusted_list_for(v.parse_token(token)["signer_der"], str(tmp_path / "tl.xml"))
    good = v.Report()
    z = export_with(token)
    v.check_tokens(z, set(z.namelist()), IMPRINT, None, [tl], good)
    assert [i["status"] for i in good.items] == ["ok"], good.items
    assert "qualified" in good.items[0]["detail"]

    tampered = bytearray(token)
    tampered[-40] ^= 1  # inside the signature
    bad = v.Report()
    z = export_with(bytes(tampered))
    v.check_tokens(z, set(z.namelist()), IMPRINT, None, [tl], bad)
    assert bad.failed and bad.items[-1]["check"] == "fake.eidas.tsr"


def test_revocation_data_is_verified_against_the_issuer():
    token = fixture("digicert.tsr")
    t = v.parse_token(token)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("META-INF/evidence/digicert.webpki.tsr", token)
        z.writestr("META-INF/evidence/digicert.webpki.L0.crl", fixture("digicert-L0.crl"))
        z.writestr("META-INF/evidence/digicert.webpki.L0.ocsp", fixture("digicert-L0.ocsp"))
    z = zipfile.ZipFile(io.BytesIO(buf.getvalue()))
    r = v.Report()
    v.revocation_lines(z, set(z.namelist()), "META-INF/evidence/digicert.webpki.tsr", t, r)
    assert r.items[0]["status"] == "ok"
    assert "L0 CRL" in r.items[0]["detail"] and "(verified)" in r.items[0]["detail"]
    assert "OCSP good" in r.items[0]["detail"]


def signed_trusted_list(path, tamper=False):
    """`trusted_list_for`'s minimal list, enveloped-signed with a throwaway key; `tamper` edits it after signing."""
    import datetime
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID
    from lxml import etree
    from signxml import XMLSigner
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "TL signer test")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key()).serial_number(1).not_valid_before(now).not_valid_after(now + datetime.timedelta(days=1)).sign(key, hashes.SHA256())
    root = etree.fromstring(open(path, "rb").read())
    signed = XMLSigner().sign(root, key=key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()), cert=cert.public_bytes(serialization.Encoding.PEM).decode())
    data = etree.tostring(signed)
    if tamper:
        data = data.replace(b"TSU test", b"TSU other")
    open(path, "wb").write(data)
    return path


def test_trusted_list_signature_is_verified_and_a_tampered_list_is_rejected(tmp_path):
    pytest.importorskip("signxml")
    token = fixture("digicert.tsr")
    good = signed_trusted_list(trusted_list_for(v.parse_token(token)["signer_der"], str(tmp_path / "good.xml")))
    bad = signed_trusted_list(trusted_list_for(v.parse_token(token)["signer_der"], str(tmp_path / "bad.xml")), tamper=True)
    r = v.Report()
    assert v.check_trusted_lists([good, bad], None, r) == [good]
    assert [i["status"] for i in r.items] == ["ok", "FAIL"], r.items
    assert "embedded certificate" in r.items[0]["detail"]
    # Without signxml-verifiable lists the eidas check sees only the good one.
    z = export_with(token)
    r2 = v.Report()
    v.check_tokens(z, set(z.namelist()), IMPRINT, None, [good], r2)
    assert r2.items[0]["status"] == "ok"


def test_attestation_chain_is_parsed_from_the_cert_nearest_the_root_and_verified(tmp_path, monkeypatch):
    archive_root = bytes(range(32)).hex()
    files = {n: fixture(f) for n, f in [("attestation.pem", "attestation-test.pem"), ("attestation.json", "attestation-test.json"), ("attestation.p7s", "attestation-test.p7s"),
                                        ("identity.pem", "identity-test.pem"), ("identity.p7s", "identity-test.p7s")]}
    def export(**override):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            for n, b in {**files, **override}.items():
                if b is not None:
                    z.writestr("META-INF/evidence/" + n, b)
        return zipfile.ZipFile(io.BytesIO(buf.getvalue()))
    roots = os.path.join(HERE, "fixtures", "attestation-test-root.pem")
    # The synthetic chain's signer digest is 07*32; pin it as a release key for this test.
    monkeypatch.setitem(v.BUGBANE_SIGNERS, "07" * 32, "test key")
    z = export()
    r = v.Report()
    v.check_attestation(z, set(z.namelist()), archive_root, roots, r)
    assert [i["status"] for i in r.items] == ["ok", "ok"], r.items
    d = r.items[0]["detail"]
    assert "StrongBox" in d and "boot verified" in d and "locked" in d and "2026-11" in d and "Pixel 4a" in d and "genuine Bugbane v10 (test key)" in d
    assert "same key on every acquisition" in r.items[1]["detail"]
    assert "StrongBox P-384 key" in d and "RSA-3072 key" in r.items[1]["detail"]
    # The forged leaf extension (software level) is ignored; a statement for another root fails; a tampered statement fails
    # the challenge; a signer not pinned is not a release; Google's roots reject the fake root; a missing identity chain fails.
    r2 = v.Report(); v.check_attestation(z, set(z.namelist()), "00" * 32, roots, r2); assert r2.failed
    z3 = export(**{"attestation.json": files["attestation.json"].replace(b'"test"', b'"other"')})
    r3 = v.Report(); v.check_attestation(z3, set(z3.namelist()), archive_root, roots, r3); assert r3.failed and "not minted" in r3.items[0]["detail"]
    monkeypatch.delitem(v.BUGBANE_SIGNERS, "07" * 32)
    r4 = v.Report(); v.check_attestation(z, set(z.namelist()), archive_root, roots, r4); assert r4.items[0]["status"] == "FAIL" and "UNKNOWN signer" in r4.items[0]["detail"]
    monkeypatch.setitem(v.BUGBANE_SIGNERS, "07" * 32, "test key")
    r5 = v.Report(); v.check_attestation(z, set(z.namelist()), archive_root, os.path.join(HERE, "fixtures", "attestation-roots.pem"), r5); assert r5.failed
    z6 = export(**{"identity.pem": None})
    r6 = v.Report(); v.check_attestation(z6, set(z6.namelist()), archive_root, roots, r6); assert r6.items[1]["status"] == "FAIL"


def test_archive_format_gates_the_checks():
    def export(index):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("hashes.csv", "")
            z.writestr("acquisition.json", index)
        return zipfile.ZipFile(io.BytesIO(buf.getvalue()))
    for index, status, word in [('{"format_version": 2}', "ok", "format 2"), ('{"format_version": 1}', "skipped", "before"), ('{}', "skipped", "before"), ('{"format_version": 3}', "FAIL", "newer")]:
        r = v.Report()
        z = export(index)
        v.run_checks(z, None, [], None, None, r)
        assert r.items[0]["check"] == "format" and r.items[0]["status"] == status and word in r.items[0]["detail"], (index, r.items)
