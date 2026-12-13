# Release signing test vectors

Shared vectors for every implementation of the release signature rules: `tools/sentinel-release`, the in-app updater, the onion mirror and `verify-release.sh`. Each case gives its inputs and the expected result, either `valid` or an error code (see `tools/sentinel-release/sentinel_release/errors.py`), so implementations can agree on why something fails, not just that it fails.

| File | What it holds |
|---|---|
| `signer-list.throwaway.json` | A 2-of-3 signer list of throwaway test signers, in the schema of `docs/release-signers.md` |
| `throwaway-signers.json` | The throwaway seeds, payment codes and addresses behind it, plus an unlisted fourth signer. **Test only:** the seeds come from public strings; never send funds to them |
| `signatures.throwaway.json` | Single signature files over one document: both accepted layouts, header bytes 31 and 32, and every layout, address, header and signature rejection |
| `real-signatures.json` | Real signatures from each listed release signer over public texts, checked against `docs/release-signers.md`, with their provenance |
| `releases/<case>/` | Complete sets of signed release files (`UPDATE-NOTICE.txt`, `MESSAGE.txt`, `SHA256SUMS` and signature files) with a `case.json` giving the time, optional `minIssued`, `minVersion` and `installedVersion`, the expected certificate and the expected result |

Signed texts are stored as JSON strings, so their bytes (LF line endings, indentation, no trailing newline) are exact.

## Real vectors

- `ashigaru-mobile-max`: made with Ashigaru Mobile (header 31).
- `ashigaru-desktop-max`: made with Ashigaru Desktop (header 32). Its signed text starts with `Ashigaru BIP47 signed message:`.
- `dojobay-operator-max`: from `data/operator.json` in Dojobay/dojobay (header 32).
- `pasted-tetragrammalol` and `pasted-wanderingking`: signatures pasted by each signer over long, indented JSON bodies; the same blocks are published in outpost-swaps/outpost `app/src/main/resources/dojo-directory.json` at `118b0c26`.
- `dojobay-seed-split-bip47-max`: a genuine signature from a listed code (from `data/seed.json` in Dojobay/dojobay) whose `BIP47:` line is split over two lines. It verifies as a plain Bitcoin signed message, and release rules must still reject it as a `layout` error.

Every tamper and threshold case uses the throwaway signers only.

## Regenerating

```sh
python3 tools/sentinel-release/tests/gen_vectors.py
```

Signing is deterministic (RFC 6979), so this reproduces the committed throwaway files exactly, and the tests fail if they drift. `real-signatures.json` is data and isn't regenerated.
