# Timestamps and chain of custody

How Bugbane proves *when* an acquisition existed and *what* it contained, without ever
exposing the phone to the services that issue the proofs.

## What is proven

Every acquisition is a ZIP inside an age file, laid out as an ETSI ASiC-E container: a
`mimetype` entry first, the artifacts, `hashes.csv` (one `path,sha256` line per artifact and
the command log, androidqf format) and `acquisition.json` as the last data entry. The
**commitment** is the RFC 4998 Evidence Record Syntax root over the archive's data objects,
every artifact listed in `hashes.csv`, the manifest itself and the index, taken as one ERS
data group: the sha256 of their sorted sha256 digests concatenated. Changing any object
changes the root. Every proof binds to those 32 bytes, so a verifier recomputes the root from
the archive, checks one equality per proof, and the manifest against the artifacts. Because
the objects form an ERS group, one evidence record covers the whole archive and still proves
any single object: a partial export can carry one artifact, the record and the other objects'
digests, and verify.

Three independent proofs, each needing a different institution to fail:

| kind | proof | trust anchor | what it says |
|---|---|---|---|
| `webpki` | RFC 3161 token from a public TSA (DigiCert, Sectigo, GlobalSign, Certum, SSL.com, IdenTrust, QuoVadis) | browser root stores | the commitment existed before the token time |
| `eidas` | RFC 3161 token from a qualified TSA (Belgian federal TSA, Izenpe) | EU trusted lists | a qualified electronic time stamp, with legal presumption of accuracy under eIDAS |
| `ots` | OpenTimestamps proof | the Bitcoin block chain | the commitment existed before a block, publicly and permanently |

Tokens from different members of the same pool are interchangeable; the user chooses
which kinds to collect.

## Components

```
phone                                   gateway (update.bugbane.org)              upstreams
──────────────────────────────          ────────────────────────────────          ────────────────
archive close ─ digest ─┐               POST /v1/timestamp?want=webpki,eidas,ots   TSAs (one per pool,
                        │ OHTTP relay   ├─ one TSA per wanted pool, random,  ──►   random, retried)
TimestampWorker ────────┼─────────────► │  another of the pool on failure           OTS calendars
  (want = missing ∩     │               └─ digest to one calendar          ──►   (alice, bob)
   chosen kinds)        │               GET  /v1/ots/<calendar>/<commitment> ──►   calendar retrieval
                        │               GET  /v1/crl/<tsa>/<level>          ──►   CA CRLs (cached 1 h)
sidecar timestamps/ ◄───┘               POST /v1/ocsp/<tsa>/<level>         ──►   CA OCSP responders
export = archive + sidecar (re-encrypted, fresh key)
```

**App.** `EncryptedAcquisitionWriter` collects each object's digest as it is written and
computes the root once the index is in; `AcquisitionRunner` writes it to
`timestamps/ers-root.sha256` next to the archive. `TimestampWorker` (WorkManager, network-constrained, exponential backoff, twelve
attempts) asks only for the kinds that are both chosen in Settings and still missing.
`AcquisitionTimestamper` validates each reply and stores it verbatim, never replacing a
file. `AcquisitionExport` appends the sidecar into the export under `META-INF/timestamps/` and,
for each token, builds the evidence record and its ASiC manifest with BouncyCastle's ERS
classes. The acquisition screen shows one line per kind; Settings has one switch per kind.

**Gateway.** A Lua handler in the OHTTP gateway's nginx vhost (lsd-infra, `vhost.conf.j2`).
Stateless: it relays bytes, keeps no digests, and logs one line per request with the
outcome per kind and no client address. Rate cap 2 requests/s with a burst of 10, shared
by all clients since every request arrives through the relay. Two rounds of subrequests,
2 s connect and 5 s read each, keep the worst case under the app's 15 s timeout.
TSA replies count as granted only when the PKIStatus is granted or granted-with-mods.

**Verifier.** `verify/bugbane_verify.py`, importable as `verify_export(...)`, with a
command line. Needs `pyrage` and `asn1crypto`; uses `openssl` for chains and the
OpenTimestamps client when present.

## Privacy

The phone opens one TLS connection, to the OHTTP relay, exactly as for indicator updates.
The relay sees ciphertext; the gateway sees a 32-byte digest and a random nonce; the TSAs,
calendars and CA responders see the gateway. Public TSAs log requests, which is why the
phone never contacts them. Emulators default to no proof requests, so CI makes none.

## Logic

1. **Request.** One RFC 3161 `TimeStampReq` over the commitment, SHA-256, `certReq` set,
   64-bit random nonce. Sent as `POST /v1/timestamp?want=<kinds>`.
2. **Reply.** One key per wanted kind: `{"tsa", "tsr"}`, `{"calendar", "ots"}` or
   `{"error"}`. Always 200 for a valid request; 400 unknown kind; 429 over the cap.
3. **Validation on the phone.** A token is stored only if granted, over the same imprint
   and nonce, signed by the certificate it embeds, that certificate valid at the token's
   time with the time-stamping key usage. The OTS proof is stored if its header and digest
   match. Nothing stored is ever overwritten; a kind that failed is asked for again next run.
4. **Labels.** The card checks each `webpki` token's chain against the device's root store
   at the token's time, revocation off, and says so. Qualified signers are not in any device
   store; the verifier checks them against the trusted lists. Verification is a label, never
   a filter.
5. **Export.** The export is produced on demand with the identity unlocked, so it is the
   moment proofs join the archive: the decrypted ZIP up to its central directory, the
   `META-INF/` entries as stored entries, the old directory records, the new ones and a fresh
   end record, encrypted as a **new** age file with a fresh key and nonce. The at-rest archive
   is never modified. Without proofs the export stays the verbatim header re-wrap. The data
   objects are read back from the archive at export, so the record's root is recomputed, not
   trusted from the sidecar; a token whose imprint is not this root gets no record.
6. **Completion, later.** A pending OTS proof becomes a Bitcoin attestation hours later via
   the calendar relay. Revocation evidence dated after the token comes from the CRL and
   OCSP relays. Both belong to a periodic job that re-asks only for what is missing.

## Files

Sidecar next to `acquisition.age`, plaintext, holding nothing about the acquisition beyond
its commitment and time:

```
timestamps/ers-root.sha256        the commitment, hex
timestamps/<tsa>.webpki.tsr       RFC 3161 TimeStampResp, DER, verbatim
timestamps/<tsa>.eidas.tsr        same, from a qualified TSA
timestamps/opentimestamps.ots     detached OTS proof, pending until anchored
```

Inside an export, ASiC-E layout:

```
mimetype                                   application/vnd.etsi.asic-e+zip, first entry, stored
<artifacts>, hashes.csv, acquisition.json  the data objects
META-INF/timestamps/*                      the sidecar, verbatim
META-INF/evidencerecord001.ers             RFC 4998 record: data group + the webpki token as archive timestamp
META-INF/ASiCEvidenceRecordManifest001.xml the objects it covers, with digests, and the record's name
META-INF/evidencerecord002.ers             same for the eidas token
META-INF/ASiCEvidenceRecordManifest002.xml
```

## Verification

```sh
age -d -o a.zip acquisition-XXXX.zip.age && unzip a.zip -d a
T=a/META-INF/timestamps
openssl ts -verify -digest $(cat $T/ers-root.sha256) -sha256 -in $T/<tsa>.webpki.tsr -CAfile /etc/ssl/cert.pem
openssl ts -reply -in $T/<tsa>.eidas.tsr -text              # signer must be a granted QTST on its national trusted list
ots upgrade $T/opentimestamps.ots && ots verify $T/opentimestamps.ots
```

The root itself is recomputed by `bugbane-verify` (sha256 of the sorted sha256 digests of
every object in `hashes.csv`, plus the manifest and the index), and the evidence records
validate with BouncyCastle's `ERSEvidenceRecord` or the EU DSS library as an ASiC-E container
with evidence records.

or `bugbane-verify acquisition-XXXX.zip.age --passphrase ... --trusted-list TSL-BE.xml --trusted-list TSL-ES.xml`.

## Standards

| area | standard |
|---|---|
| time-stamp tokens | RFC 3161 (TSP), RFC 5652 (CMS), RFC 5816 (ESSCertIDv2) |
| qualified time stamps | eIDAS Regulation (EU) 910/2014 art. 41–42; ETSI TS 119 612 trusted lists (list of lists at `ec.europa.eu/tools/lotl/eu-lotl.xml`) |
| certificate validation | RFC 5280 (PKIX, CRL), RFC 6960 (OCSP) |
| Bitcoin anchoring | OpenTimestamps detached proof format and calendar protocol |
| transport | RFC 9458 (Oblivious HTTP), RFC 9292 (Binary HTTP), draft chunked OHTTP |
| at-rest and export encryption | age v1 (STREAM: ChaCha20-Poly1305 64 KiB chunks; scrypt recipient for exports) |
| commitment and records | RFC 4998 Evidence Record Syntax (one data group, archive timestamp per TSA pool), via BouncyCastle `tsp.ers` |
| container | ETSI EN 319 162 ASiC-E (`mimetype`, `META-INF/ASiCEvidenceRecordManifest*.xml`, `META-INF/evidencerecord*.ers`) over ZIP (PKWARE APPNOTE, incl. ZIP64), androidqf layout for `hashes.csv` and `acquisition.json` |
| planned | ERS timestamp renewal before signer expiry, Android key attestation for the producing device |

## Limits

- Attestation of *which device* produced the acquisition is designed, not built; the
  proofs above say when and what, not who.
- Certificate Transparency does not cover time-stamping certificates, and the EU lists are
  signed but not append-only logged. The Bitcoin proof is the only publicly logged one.
- A TSA key revoked after the fact is caught by the verifier's revocation data, not on
  the phone.
- Re-enabling a kind in Settings applies to new acquisitions only.
