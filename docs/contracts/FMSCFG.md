<sub class="doc-stamp">26.11.26 11:11</sub>

# Pointer - `FMSCFG`

| | |
| --- | --- |
| **Id** | `FMSCFG` |
| **Version** | 2.7, active; wire carrier `schemaVersion`, this product reads 1-2. Owner: FMS Companion |
| **Home** | `config-interchange/README.md` and `CONFIG_FORMAT.md` in the shared contracts catalog |
| **Role here** | producer and consumer - the `.fmscfg` importer, and the writer of `schemaVersion` 2 files and `FMSCFG1:` QR payloads when a user shares an SFTP resource |

## What this repository must do to stay conformant

- Refuse a `schemaVersion` above the supported one before reading any field, with an "update the app"
  message and no partial import.
- Ignore an unknown `accessPaths[].kind`; take every missing optional root field at the default the
  contract's table gives, never at a local choice.
- A `rendezvousTunnel` path still carries a valid `host` and `port` and is written last (2.4 rule 7);
  an `accessNote`, when written, is in the exporter's UI language and its English copy is mandatory
  (2.3, 2.5).
- The writer states `roots[].readOnly` explicitly, `true` included; a reader still takes an absent
  `readOnly` as read-only (2.5).
- Import merges by path and never replaces what the user already has.
- Keep the canonical vectors byte-identical to the catalog's - a change to those bytes is a contract
  change, not a test update.
- The writer is pinned to its own bytes, and every way they differ from the canonical vectors is named
  by the conformance test below. A change to those bytes is a change to what the app writes at a
  contract boundary: agree it with the owner first.
- The writer is a named producer (2.2 header). Rule 5 binds it to its own pinned bytes plus the
  itemized difference from the canonical vectors; the canonical vectors are the importer's fixture.
- An empty or whitespace-only `password` means "not carried": ask the user before anything is created,
  and never create a resource that cannot log in. An export that leaves the password out writes
  `"password":""` and never omits the key (2.2 amendment, item C).
- An absent, blank or non-`SHA256:<base64>` `hostKeyFingerprintSha256` refuses the whole file before anything is
  written, with a message naming the fingerprint and the next step, and the writer writes only the canonical
  spelling of the pin (2.7); a document with no `lan`, `ipv6` or `portforward` path is refused whole with its own message (2.6,
  C2 and C3); the writer refuses to export an SFTP resource that has no host-key pin (S4649).
- The payload is a secret (rule 6): no log line, diagnostic or crash report may carry a password, a PIN
  or the payload; exported files stay in the app's private cache and are replaced on the next export.

## Where it lives here

- Reader: `app_v2/.../data/companion/CompanionConfigParser.kt`, `CompanionConfigDto.kt`,
  `CompanionResourceTokens.kt`; `app_v2/.../domain/usecase/companion/ImportCompanionConfigUseCase.kt`.
- Writer: `app_v2/.../data/companion/CompanionConfigSerializer.kt`,
  `app_v2/.../domain/usecase/companion/ExportCompanionConfigUseCase.kt`,
  `app_v2/.../ui/companionimport/qr/`.
- Vectors: `app_v2/src/test/java/.../golden/CompanionConfigGoldenTest.kt`,
  `app_v2/src/test/java/.../data/companion/CompanionConfigParserTest.kt`.
- Writer conformance: `app_v2/src/test/java/.../domain/usecase/companion/ExportCompanionConfigConformanceTest.kt`.
