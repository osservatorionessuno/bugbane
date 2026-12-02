"""pytest for the verifier: run `pytest verify/`. Needs openssl on PATH for the signature cases."""
import base64
import hashlib
import io
import os
import zipfile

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
        z.writestr("META-INF/timestamps/fake.eidas.tsr", token)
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
        z.writestr("META-INF/timestamps/digicert.webpki.tsr", token)
        z.writestr("META-INF/timestamps/digicert.webpki.L0.crl", fixture("digicert-L0.crl"))
        z.writestr("META-INF/timestamps/digicert.webpki.L0.ocsp", fixture("digicert-L0.ocsp"))
    z = zipfile.ZipFile(io.BytesIO(buf.getvalue()))
    r = v.Report()
    v.revocation_lines(z, set(z.namelist()), "META-INF/timestamps/digicert.webpki.tsr", t, r)
    assert r.items[0]["status"] == "ok"
    assert "L0 CRL" in r.items[0]["detail"] and "(verified)" in r.items[0]["detail"]
    assert "OCSP good" in r.items[0]["detail"]
