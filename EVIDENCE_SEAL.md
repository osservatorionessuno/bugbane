# Evidence seal

This document describes the evidence seal: how Bugbane binds an acquisition to a point in
time and how a third party verifies that binding. It covers the data model, the on-device logic, the gateway, the
export format and the verification procedure.

## 1. Definitions

| term | definition |
|---|---|
| archive | `acquisition.age`: an age v1 file whose plaintext is a ZIP. Written once, never modified. |
| data object | A ZIP entry covered by the commitment: every artifact listed in `hashes.csv` (including `command.log`), `hashes.csv` itself and `acquisition.json`. An artifact the free-space guard cut short is listed with the digest of the bytes stored and named in `acquisition.json` under `truncated_artifacts`, so nothing in the archive is outside the commitment. |
| digest | SHA-256 of a data object's bytes. For artifacts, the value listed in `hashes.csv`. |
| commitment | The RFC 4998 root over the data objects taken as one data group: `SHA-256(d₁ ‖ d₂ ‖ … ‖ dₙ)` with the digests sorted as byte strings; for `n = 1` the single digest. Stored as hex in `evidence/ers-root.sha256`. |
| proof | A statement, issued by a third party, that the commitment existed at or before a time. |
| sidecar | The plaintext directory `evidence/` next to the archive, holding the commitment and the proofs. |
| kind | One of the three proof types: `webpki`, `eidas`, `ots`. |
| pool | The set of RFC 3161 authorities the gateway may use for a kind. |

## 2. Proof kinds

| kind | standard | issuers (pool) | trust anchor | statement |
|---|---|---|---|---|
| `webpki` | RFC 3161 time-stamp token | DigiCert, Sectigo, GlobalSign, Certum, SSL.com, IdenTrust, QuoVadis | roots in browser root stores | the commitment existed before the token's `genTime` |
| `eidas` | RFC 3161 time-stamp token from a qualified trust service provider | Belgian federal TSA, Izenpe | the national trusted lists under ETSI TS 119 612 | a qualified electronic time stamp under eIDAS art. 42 |
| `ots` | OpenTimestamps detached proof | calendars `alice`, `bob` | the Bitcoin block chain | the commitment existed before a given block |

All kinds bind to the same 32-byte commitment. Members of a pool are interchangeable. Users
get `webpki` by default; analysts choose on an onboarding slide that proposes every kind.
Settings can change the choice later. On emulators no kind is selected by default or proposed.

## 3. Components

```mermaid
flowchart LR
  subgraph phone
    W[EncryptedAcquisitionWriter<br/>computes the commitment]
    J[TimestampWorker<br/>asks for missing kinds]
    S[(sidecar<br/>evidence/)]
    E[AcquisitionExport<br/>builds the ASiC-E export]
  end
  R[OHTTP relay<br/>sees ciphertext]
  subgraph gateway["gateway: update.bugbane.org (nginx + Lua)"]
    T["/v1/timestamp"]
    O["/v1/ots/…"]
    C["/v1/crl/…  /v1/ocsp/…"]
  end
  TSA[TSAs, one per pool]
  CAL[OTS calendars]
  CA[CA CRL and OCSP services]
  W --> S
  J --> R --> T
  T --> TSA
  T --> CAL
  O --> CAL
  C --> CA
  S --> J
  S --> E
```

| component | location | responsibility |
|---|---|---|
| `EncryptedAcquisitionWriter` | app, `qf/storage` | writes the ZIP inside age; records each data object's digest; computes the commitment after the index is written |
| `AcquisitionRunner` | app, `qf` | writes `evidence/ers-root.sha256` after the archive is closed |
| `TimestampWorker` | app, `workers` | WorkManager job; requests the selected kinds that are still missing |
| `AcquisitionTimestamper` | app, `timestamp` | builds the request, validates replies, stores proofs |
| `RevocationCollector`, `OtsCompleter`, `EvidenceWorker` | app, `timestamp`, `workers` | a day after the tokens, then daily: collect CRL and OCSP data per chain level, evaluate the signer, complete the OTS proof |
| `Evidence` | app, `qf/evidence` | RFC 4998 root, evidence records and ASiC manifests, via BouncyCastle `tsp.ers` |
| `AcquisitionExport` | app, `share` | export with proofs appended as `META-INF/` entries |
| gateway | lsd-infra, `vhost.conf.j2` | stateless relay to TSAs, calendars and CA services |
| `bugbane_verify.py` | `verify/` | offline verification of an export |

## 4. Logic

### 4.1 Acquisition and proof collection

```mermaid
sequenceDiagram
  participant A as Acquisition
  participant S as sidecar
  participant J as TimestampWorker
  participant G as gateway (via OHTTP)
  participant U as TSAs / calendar
  A->>A: write artifacts, hashes.csv, acquisition.json; collect digests
  A->>S: ers-root.sha256 = commitment
  A->>J: enqueue (only if a kind is selected)
  loop until selected kinds stored, at most 12 attempts
    J->>G: POST /v1/timestamp?want=<missing kinds> (TimeStampReq over the commitment)
    G->>U: one TSA per pool, random; digest to one calendar
    U-->>G: tokens, proof
    G-->>J: {kind: proof | error} per wanted kind
    J->>J: validate each proof
    J->>S: store new files; never overwrite
  end
```

| step | rule |
|---|---|
| request | `TimeStampReq`, SHA-256 imprint = commitment, `certReq = true`, 64-bit random nonce |
| wanted kinds | selected in Settings ∩ not yet stored |
| retry | exponential backoff from 10 min, WorkManager cap 5 h; 12 attempts ≈ 35 h; network required |
| no kind selected | no job is enqueued; no network traffic |

### 4.2 Validation on the phone

| check | applies to | on failure |
|---|---|---|
| PKIStatus granted or granted-with-mods | RFC 3161 | reply discarded |
| imprint algorithm and value equal the request's | RFC 3161 | reply discarded |
| nonce equals the request's | RFC 3161 | reply discarded |
| signature verifies with the embedded signer certificate; ESSCertID matches; certificate valid at `genTime`; EKU `id-kp-timeStamping` | RFC 3161 | reply discarded |
| signer chains to a root in the device's trust store at `genTime`, revocation disabled | `webpki`, display only | label "not verified by this device" |
| signer revoked: a CRL issued and signed by the signer's CA listing its serial, or an OCSP response signed by that CA (or its OCSP-signing delegate) with status revoked | level 0 of each token, after collection | `<tsa>.<pool>.revoked` written with the revocation time; the pool counts as missing; a token from another authority is requested; the revoked token is kept |
| header, version, SHA-256 op and digest equal the commitment | `ots` | reply discarded |

Qualified status of `eidas` signers is not checked on the phone; the device has no copy of the
trusted lists. Chain checks do not fetch anything.

### 4.3 Export

```mermaid
sequenceDiagram
  participant U as user
  participant E as AcquisitionExport
  participant Z as archive (age + ZIP)
  participant S as sidecar
  U->>E: export or share (identity unlocked)
  E->>Z: read hashes.csv and acquisition.json; recompute the commitment
  E->>S: read proofs
  E->>E: per RFC 3161 token: evidence record + ASiC manifest
  E->>Z: decrypt up to the central directory
  E-->>U: new age file: fresh key and nonce; data objects, META-INF entries, rebuilt directory
```

| property | value |
|---|---|
| output | `acquisition-<id>.zip.age`, age v1, scrypt recipient, plaintext is an ASiC-E ZIP |
| encryption | whole payload re-encrypted under a fresh file key and nonce; no chunk shared with the at-rest archive |
| without proofs | header re-wrap only; payload copied verbatim |
| appended entries | stored (uncompressed); ZIP64 end records preserved or added when required |
| share size | computed from the directory and the proofs before streaming; proofs snapshotted at enqueue |
| token with a different imprint | raw file exported; no evidence record |

### 4.4 Export layout

| entry | origin | content |
|---|---|---|
| `mimetype` | writer, first entry, stored | `application/vnd.etsi.asic-e+zip` |
| artifacts, `hashes.csv`, `acquisition.json` | writer | data objects, androidqf layout |
| `META-INF/evidence/ers-root.sha256` | sidecar | commitment, hex |
| `META-INF/evidence/<tsa>.<pool>.tsr` | sidecar | `TimeStampResp`, DER, verbatim |
| `META-INF/evidence/opentimestamps.ots` | sidecar | OTS proof as received, pending |
| `META-INF/evidence/opentimestamps.bitcoin.ots` | sidecar | the same proof completed with the calendar's continuation up to a Bitcoin block header attestation |
| `META-INF/evidence/<tsa>.<pool>.L<n>.crl`, `.ocsp` | sidecar | revocation data for chain level `n` of that token's signer (0 = signer), DER |
| `META-INF/evidencerecord00N.ers` | export | RFC 4998 `EvidenceRecord`: the data group and token N as archive timestamp |
| `META-INF/ASiCEvidenceRecordManifest00N.xml` | export | ETSI EN 319 162 manifest: data objects, digests, reference to record N |

## 5. Gateway

| route | method | input | output |
|---|---|---|---|
| `/v1/timestamp?want=k1,k2` | POST | `TimeStampReq` (DER), `want` ⊆ {`webpki`, `eidas`, `ots`}, default all | JSON, one key per wanted kind: `{"tsa","tsr"}`, `{"calendar","ots"}` or `{"error"}`; 200 for a valid request, 400 unknown kind, 405, 429 |
| `/v1/ots/<calendar>/<commitment hex>` | GET | — | the calendar's `/timestamp/<commitment>` response: 404 while pending, then the remaining ops and the Bitcoin attestation |
| `/v1/crl/<tsa>/<level>` | GET | — | the CRL of chain level `level` (0 = signer's CA), cached 1 h |
| `/v1/ocsp/<tsa>/<level>` | POST | OCSP request built by the client | the responder's answer |

| property | value |
|---|---|
| TSA selection | random member of each wanted pool; one more member of the pool on failure; two rounds |
| upstream timeouts | 2 s connect, 5 s read, 4 s across a host's addresses; worst case under the app's 15 s |
| granted | PKIStatus 0 or 1 in the DER reply; anything else is a failure for that member |
| OTS proof | fixed header, version 1, SHA-256 op, digest, calendar response verbatim; no blinding nonce |
| rate cap | 2 requests/s, burst 10, one shared key (all clients arrive through the relay) |
| state | none; no digest is stored |
| log | one line per request: time, status, duration, `want`, outcome per kind; no client address, no digest |

Revocation data is fetched by `EvidenceWorker` a day after the tokens are stored, and daily
for up to 30 days, so that its issue time is after `genTime`. The phone builds OCSP requests
with BouncyCastle from the token's chain; the gateway relays bytes. A chain level is settled
once it holds data signed by that level's issuer and dated after the token; a stored file is
replaced only by a later-dated one. Data whose signature does not verify is stored but settles
nothing and revokes nothing. SSL.com and Izenpe publish no OCSP responder for
these chains; Certum's answers "unknown" for its current signer. CRLs then apply. The signer's own
status is evaluated on the phone as in section 4.2; higher levels are collected only.

## 6. Verification

Inputs: the export, its passphrase, a root bundle for `webpki`, the national trusted lists for
`eidas`.

| step | check | tool |
|---|---|---|
| 1 | decrypt; every `hashes.csv` entry is present with the listed SHA-256 | `age`, `sha256sum` or `bugbane-verify` |
| 2 | recompute the commitment from the data objects; equals `ers-root.sha256` | `bugbane-verify` |
| 3 | `mimetype` is first; each manifest's digests match the entries and its record exists | `bugbane-verify` |
| 4 | each token: granted, imprint = commitment, signature and chain to a root | `openssl ts -verify -digest <root> -sha256 -in <token> -CAfile <bundle>` |
| 5 | each trusted list: its XMLDSig verifies with the embedded certificate, and that certificate is one the list of lists names for the territory; the list of lists itself is signed by a certificate published in the Official Journal (pinned in `verify/fixtures/lotl-signers.pem`). Then each `eidas` signer: a granted `QTST` service on its verified national list at `genTime` | `bugbane-verify --trusted-list --lotl` |
| 5a | signer revocation: level-0 CRL verified against the issuing CA and searched for the serial; OCSP response verified and read; revoked before `genTime` fails the token, after it is reported | `bugbane-verify` (openssl for signatures) |
| 6 | each evidence record validates for each data object | BouncyCastle `ERSEvidenceRecord.validatePresent`, or EU DSS on the container |
| 7 | OTS proof: commits to the root; pending or anchored at block height | `ots upgrade`, `ots verify` |

`bugbane-verify` performs 1–5 and 7, reports 6 as present, exits 0 when nothing failed and
marks checks it could not run as skipped.

## 7. Privacy

| party | sees |
|---|---|
| OHTTP relay | ciphertext, the phone's address |
| gateway | commitment, nonce, wanted kinds; no client address |
| TSAs, calendars, CA services | the gateway's address, the commitment |
| the phone opens | one TLS connection, to the relay, as for indicator updates |

The sidecar holds the commitment, tokens, proofs and revocation data; none of these identify
artifacts. Artifact names and digests appear only inside the encrypted archive and the export.

## 8. Standards

| area | standard |
|---|---|
| time-stamp tokens | RFC 3161; RFC 5652 (CMS); RFC 5816 (ESSCertIDv2) |
| qualified time stamps | Regulation (EU) 910/2014 art. 41–42; ETSI TS 119 612 (trusted lists); list of lists at `ec.europa.eu/tools/lotl/eu-lotl.xml` |
| commitment and records | RFC 4998 Evidence Record Syntax, one data group, archive timestamp per pool |
| container | ETSI EN 319 162 ASiC-E; ZIP (PKWARE APPNOTE, ZIP64); androidqf layout |
| certificate validation | RFC 5280 (PKIX, CRL); RFC 6960 (OCSP) |
| Bitcoin anchoring | OpenTimestamps detached proof format and calendar protocol |
| transport | RFC 9458 (Oblivious HTTP); RFC 9292 (Binary HTTP); draft-ietf-ohai-chunked-ohttp |
| encryption | age v1; STREAM with ChaCha20-Poly1305, 64 KiB chunks; scrypt recipient for exports |

## 9. Status

| item | state |
|---|---|
| commitment, proofs, worker, settings, acquisition-screen card | implemented |
| gateway routes in section 5 | deployed |
| export with evidence records and manifests | implemented |
| offline verifier | implemented; evidence records and revocation data reported, not validated |
| revocation data per chain level | implemented: collected daily after the tokens; signer status evaluated, replacement token requested on revocation |
| OTS completion (Bitcoin attestation) | implemented: the daily job replays the pending proof to the calendar commitment, fetches the continuation via the gateway, splices and stores it |
| ERS timestamp renewal before signer expiry | planned |
| hash renewal (new digest algorithm) | not supported; needs the artifact bytes |
| trusted-list mirror and in-app qualified-status check | planned |
| EU DSS validation run of an export | not performed |

## 10. Limitations

- The proofs state when the commitment existed and what it covers. They do not identify the device or the operator.
- Time-stamping certificates are outside Certificate Transparency; the trusted lists are signed but not append-only logged. Only the Bitcoin proof is publicly logged.
- A replacement token obtained after a revocation proves existence as of its own time; the original time rests on the other proofs.
- A kind enabled in Settings after an acquisition is not fetched for that acquisition.
- Exports made before the ASiC layout carry `evidence/hashes.csv.sha256` as commitment; the verifier accepts both.
