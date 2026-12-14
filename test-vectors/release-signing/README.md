# Release signing test vectors

Shared vectors for every implementation of the release signature rules: `tools/sentinel-release`, the in-app updater, the onion mirror and `verify-release.sh`. Each case gives its inputs and the expected result, either `valid` or an error code (see `tools/sentinel-release/sentinel_release/errors.py`), so implementations can agree on why something fails, not just that it fails.

| File | What it holds |
|---|---|
| `signer-list.throwaway.json` | A 2-of-3 signer list of throwaway test signers, in the schema of `docs/release-signers.md` |
| `throwaway-signers.json` | The throwaway seeds, payment codes and addresses behind it, plus an unlisted fourth signer. **Test only:** the seeds come from public strings; never send funds to them |
| `signatures.throwaway.json` | Single signature files over one document: both accepted layouts, header bytes 31 and 32, and every layout, address, header and signature rejection |
| `real-signatures.json` | Real signatures from each listed release signer over public texts, checked against `docs/release-signers.md`, with their provenance |
| `releases/<case>/` | Complete sets of signed release files (`UPDATE-NOTICE.txt`, `MESSAGE.txt`, `SHA256SUMS` and signature files) with a `case.json` giving the time, optional `minIssued`, `minVersion` and `installedVersion`, the expected certificate and the expected result |

The release cases use the lowercase tag style settled in #823: `Tag: v6.1.0`, and the source zip `sentinel-android-v6.1.0-source.zip`. `historical-uppercase-tag` is a valid release whose `Tag` and source zip use the capital `V` that `V6.0.0` used; it shows that verification still accepts that form. APK file names follow the published release assets, `Sentinel_<tag>_production.apk`: `Sentinel_v6.1.0_production.apk` in the lowercase cases, and `Sentinel_V6.1.0_production.apk` in `historical-uppercase-tag`, as in the published `Sentinel_V6.0.0_production.apk`.

Signed texts are stored as JSON strings, so their bytes (LF line endings, indentation, no trailing newline) are exact.

## Real vectors

| Vector | Source | Layout, header |
|---|---|---|
| `ashigaru-mobile-max` | A real Ashigaru Mobile signature (PayNym, Sign message) from the signer, Dec 2026 | mobile, 31 |
| `ashigaru-desktop-max` | A real Ashigaru Desktop export from the signer, Dec 2026, copied byte for byte (sha256 `14fe7656c15e7d726dd1b2426a35c84f9184cd7bd385199cc0c7fa0d1aaa0b48`). Its signed text starts with `Ashigaru BIP47 signed message:` | desktop, 32 |
| `dojobay-operator-max` | Dojobay/dojobay `data/operator.json`, field `verifySigned`, at `ebadaba1` | mobile, 32 |
| `pasted-tetragrammalol` | A signature pasted by the signer, Dec 2026 | mobile, 31 |
| `pasted-wanderingking` | A signature pasted by the signer, Dec 2026 | mobile, 31 |
| `dojobay-seed-split-bip47-max` (negative) | Dojobay/dojobay `data/seed.json`, `nodes[0].signed`, at `63e9e429`. A genuine signature from a listed code whose `BIP47:` line is split over two lines. It verifies as a plain Bitcoin signed message, and release rules must still reject it as a `layout` error | split line, 31 |

The commits are the ones that last changed those files, read from GitHub. The Dojobay source files at those commits match the copies the vectors were taken from.

### Operational fields in the real vectors

The real signatures cover the texts their signers actually signed, byte for byte, so every field inside those texts has to stay. Replacing any of them with synthetic data would break the signature. These are the fields inside signed real-world examples:

| Vector | Signed text | Fields that must stay |
|---|---|---|
| `dojobay-operator-max` | A Dojo Bay onion URL | The `.onion` host |
| `pasted-tetragrammalol` | A Dojo pairing block | The pairing type and version, the API key, and the pairing and explorer `.onion` URLs |
| `pasted-wanderingking` | A Dojo pairing block | The pairing type and version, the API key, and the pairing and explorer `.onion` URLs |
| `dojobay-seed-split-bip47-max` | A Dojo pairing block | The pairing type and version, the API key, and the pairing and explorer `.onion` URLs |

Each signature file also carries the signer's payment code on its `BIP47:` line and their mainnet notification address on its `Address:` line. Both are public and pinned in `docs/release-signers.md`.

Everything outside the signed bytes is kept only where it helps trace a vector: the Dojobay repository, path, field and commit. The directory node names and the second publication location that earlier versions recorded weren't needed to verify anything, and have been removed. `ashigaru-mobile-max` and `ashigaru-desktop-max` sign a short plain text with no operational fields.

These directory blocks are public listings that were already published in those repositories.

### Allowlist for locator and wallet material

`public-material-allowlist.json` lists every bitcoin address, payment code, 64-hex value that isn't the SHA-256 of a committed file, and `.onion` host in this directory, in `tools/sentinel-release/tests/` and in `docs/release-signers.md`, with the reason each one stays. `tools/sentinel-release/tests/test_public_material.py` fails if anything else appears, including extended keys (xpub, ypub, zpub, tpub and similar) and bech32 addresses, or if an allowlist entry is no longer present.

Every tamper and threshold case uses the throwaway signers only.

## Regenerating

```sh
python3 tools/sentinel-release/tests/gen_vectors.py
```

Signing is deterministic (RFC 6979), so this reproduces the committed throwaway files exactly, and the tests fail if they drift. `real-signatures.json` is data and isn't regenerated.
