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
| `pasted-tetragrammalol` | A signature pasted by the signer, byte-identical to node `mainnet-otto-no-cry` in outpost-swaps/outpost `app/src/main/resources/dojo-directory.json` at `118b0c26` | mobile, 31 |
| `pasted-wanderingking` | A signature pasted by the signer, byte-identical to node `testnet-wanderinking072` in the same outpost file at `118b0c26` | mobile, 31 |
| `dojobay-seed-split-bip47-max` (negative) | Dojobay/dojobay `data/seed.json`, `nodes[0].signed`, at `63e9e429`; also published as node `mainnet-maxtannahill` in the outpost file at `118b0c26`. A genuine signature from a listed code whose `BIP47:` line is split over two lines. It verifies as a plain Bitcoin signed message, and release rules must still reject it as a `layout` error | split line, 31 |

The commits are the ones that last changed those files, read from GitHub. The Dojobay source files at those commits match the copies the vectors were taken from, and the outpost file at `118b0c26` contains the pasted blocks byte for byte.

The directory blocks (the Dojobay and outpost sources, and the pasted signatures) contain Dojo URLs, pairing codes and API keys. These are public directory listings that were already published in those repositories.

Every tamper and threshold case uses the throwaway signers only.

## Regenerating

```sh
python3 tools/sentinel-release/tests/gen_vectors.py
```

Signing is deterministic (RFC 6979), so this reproduces the committed throwaway files exactly, and the tests fail if they drift. `real-signatures.json` is data and isn't regenerated.
