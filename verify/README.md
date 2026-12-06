# Verifying a Bugbane export

`bugbane_verify.py` checks an exported acquisition offline, with no account and no
network: the artifacts against the manifest, every timestamp proof against the
commitment it attests, and the device attestation the timestamps cover.

```sh
pip install -r requirements.txt            # pyrage, asn1crypto (+ optional certifi, opentimestamps-client, signxml)
python3 bugbane_verify.py acquisition-XXXX.zip.age --lotl eu-lotl.xml --trusted-list tsl-be.xml --trusted-list TSL.xml
# asks for the passphrase without echo; --passphrase "..." passes it on the command line instead, for scripts
```

What is checked and what each line means:

| line | meaning |
|---|---|
| `format` | `format_version` in `acquisition.json`: 2 is the layout this script implements; 1, or no field, is an archive from before the seal, checked for its artifacts only; a newer number stops the run |
| `artifacts vs hashes.csv` | every file listed in the manifest is present and its sha256 matches; artifacts the phone's free-space reserve cut short are listed as stored and counted, with their names in `acquisition.json` |
| `list of lists`, `trusted list <file>` | with `signxml` installed: each trusted list's XML signature verifies with the certificate it embeds; with `--lotl`, that certificate is one the EU list of lists names for the territory, and the list of lists is itself signed by a certificate published in the Official Journal (`fixtures/lotl-signers.pem`). A list that fails is not used for the eidas check |
| `commitment` | `META-INF/evidence/ers-root.sha256` equals the RFC 4998 root recomputed from the archive (sha256 of the sorted digests of every artifact in `hashes.csv`, the manifest, the index and, when present, the three attestation files); this is the value every time proof commits to |
| `container` | the export is an ETSI ASiC-E container, `mimetype` first |
| `ASiCEvidenceRecordManifest00N.xml` | the manifest's data objects and digests match the archive and its evidence record is present; validate the record itself with BouncyCastle's `ERSEvidenceRecord` or EU DSS |
| `<tsa>.webpki.tsr` | an RFC 3161 token granted over that digest, signed by the named authority at the given time, with signature and chain verified by `openssl ts -verify` against `--ca-file` (Mozilla's bundle from `certifi` by default) |
| `<tsa>.eidas.tsr` | the token was granted over the commitment, its signer is listed as a granted qualified time-stamp service on the given national trusted list at the token's time, and the signature verifies with that listed signer as the anchor; together that makes it a qualified electronic time stamp under eIDAS |
| `<tsa>.<pool> revocation` | the CRLs and OCSP responses the app collected per chain level (`L0` is the signer) a day or more after the token. Level 0 is evaluated: the CRL's signature is verified against the issuing CA and searched for the signer's serial, the OCSP response is verified and read. A revocation dated before the token fails it; one dated after is a warning. Higher levels are listed with dates |
| `opentimestamps.ots` | the OpenTimestamps proof as received: commits to the commitment, pending at the named calendar |
| `opentimestamps.bitcoin.ots` | the completed proof: commits to the commitment and is anchored in the shown Bitcoin block; confirm the block header against any node or explorer |
| `attestation`, `identity` | the statement in `attestation.json` names the archive root (the same root without the attestation files) and its SHA-256 is the challenge of the key minted for it; `openssl cms` verifies `attestation.p7s` over it with the chain's leaf as the only possible signer; `openssl verify` chains the leaf to Google's hardware attestation roots (`fixtures/attestation-roots.pem`, or `--attestation-roots`). The line then states what the hardware reported in the extension nearest the root: StrongBox or TEE, verified-boot state, bootloader lock, OS patch level, model, app package with version and signing-certificate digest. The package must be Bugbane with a signing digest among the release keys pinned in `BUGBANE_SIGNERS`; otherwise the line says UNKNOWN and fails. On an analyst's export the `identity` line checks the kept key named in the statement: its chain, its signature, and the fingerprint to compare across exports. A software-only key fails: it proves nothing about the device |

Trusted lists are the official EU source for qualified status: the list of lists is at
https://ec.europa.eu/tools/lotl/eu-lotl.xml and points at each national list (Belgium:
https://tsl.belgium.be/tsl-be.xml, Spain: https://tsl.digital.gob.es/TSL.xml). Download the
list of lists and the ones for the signers in the export, and pass them with `--lotl` and
`--trusted-list`. The list of lists' signing certificates are pinned in
`fixtures/lotl-signers.pem`; compare them with the Official Journal notice before relying on
a verdict, and refresh the file when the EU rotates them.

To complete a pending Bitcoin proof once a few hours have passed:

```sh
ots upgrade evidence/opentimestamps.ots && ots verify evidence/opentimestamps.ots
```

Doing it by hand, without this script:

```sh
age -d -o a.zip acquisition-XXXX.zip.age && unzip a.zip -d a
T=a/META-INF/timestamps
openssl ts -verify -digest $(cat $T/ers-root.sha256) -sha256 -in $T/<tsa>.webpki.tsr -CAfile /etc/ssl/cert.pem
openssl ts -reply -in $T/<tsa>.eidas.tsr -text           # signer, time, policy
```

Exit status is 0 when nothing failed. Checks that could not run, for example a missing
trusted list, are reported as `skipped`; findings that need a human decision, such as a signer
revoked after the token time, are `warn`. Neither fails the run.
