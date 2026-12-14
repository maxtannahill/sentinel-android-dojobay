# Releasing Sentinel

This is the step-by-step release process. It covers what CI does, what the
signers do offline, the release gate, the hash log, the heartbeat that keeps the
update notice fresh, and changing the signer list.

Two separate things protect a release:

- **The APK signing key.** One production key, held offline by the production
  signing owner. Android pins it. It never goes into CI or GitHub secrets.
- **The release signers.** 2 of the 3 payment codes in
  [release-signers.md](release-signers.md) sign `MESSAGE.txt` and
  `UPDATE-NOTICE.txt` as Bitcoin signed messages, in Ashigaru.

CI holds neither. It builds and attests the unsigned production APK and the
source zip, and checks the final release before it's published.

## Tags

- Stable releases are tagged `v<major>.<minor>.<patch>`, for example `v6.1.0`.
  `V6.0.0` and earlier keep their capital `V` as published.
- Release candidates are tagged `v<major>.<minor>.<patch>-dojobay.N`, for
  example `v6.1.0-dojobay.1`. They're published as pre-releases with the
  Sentinel Beta APK and never appear in the stable update notice.

## Release files

A stable release holds exactly these assets:

| Asset | Made by |
|---|---|
| `Sentinel_<tag>_production.apk` | Signed offline by the production signing owner. The only APK |
| `sentinel-android-<tag>-source.zip` | `git archive` from the tag, in the pinned container. CI attaches it to the draft |
| `SHA256SUMS` | `sentinel-release sums`, over the APK and the source zip |
| `MESSAGE.txt` | `sentinel-release message` |
| `RELEASE-BIP47-SIGNATURE.<id>.txt` | One per signer, over `MESSAGE.txt` |
| `UPDATE-NOTICE.txt` | `sentinel-release notice` |
| `UPDATE-NOTICE-BIP47-SIGNATURE.<id>.txt` | One per signer, over `UPDATE-NOTICE.txt` |
| `SHA256SUMS.asc` | Optional, during the PGP changeover only |

The unsigned APK that CI builds, `Sentinel_<tag>_production-unsigned.apk`, is
never a release asset. It stays a workflow artifact, so neither Obtainium nor a
user can pick the wrong APK.

## What CI does on a tag

The tag workflow (`.github/workflows/build-staging-apk.yml`):

1. Builds and tests as on any push, including the NewApi and release-dex
   guards. The Sentinel Beta (staging) release APK is signed with the CI Beta
   key from the `ANDROID_RELEASE_*` secrets. That key is attached to the
   staging flavor only, and a guard fails the run if the production release APK
   it builds is signed at all.
2. Builds the unsigned production APK and the source zip in the pinned release
   container with `scripts/release-build.sh`, exactly as a signer rebuilds
   them ([reproducible-builds.md](reproducible-builds.md)).
3. Attests both with `actions/attest-build-provenance` and keeps them, with
   `build-sha256sums.txt` and `build-info.txt`, as the workflow artifact
   `sentinel-release-build-<tag>` (kept 90 days).
4. Then:
   - **Stable tag:** creates a **draft** release holding only the source zip.
   - **Release candidate tag:** publishes a pre-release with the Beta APK, the
     source zip and `SHA256SUMS.txt`.

CI never creates a release with a production APK, and never holds the
production key or a signer's key.

## Step by step

1. **Release PR.** Bump the version and update the changelog, and
   `docs/release-signers.md` and the app's pinned list if the signer list
   changes (see [Changing the signer list](#changing-the-signer-list)).
   Another maintainer approves it, and it's merged to master. Check that
   `.gitattributes` has no `export-ignore` entries you didn't mean.
2. **Tag.** An org admin creates a signed tag on the merge commit, for example
   `git tag -s v6.1.0 -m v6.1.0`, and pushes it.
3. **CI build.** Wait for the tag workflow. Note the unsigned APK's sha256 from
   the run summary, and download the `sentinel-release-build-<tag>` artifact.
   Optionally check its attestation:

   ```
   gh attestation verify Sentinel_<tag>_production-unsigned.apk --repo Sentinel-Watch-OSP/sentinel-android
   gh attestation verify sentinel-android-<tag>-source.zip --repo Sentinel-Watch-OSP/sentinel-android
   ```

4. **Production signing.** The production signing owner rebuilds from the tag
   in the pinned container (`scripts/release-build.sh <tag>`), checks that the
   unsigned APK's sha256 matches CI's, and signs offline:

   ```
   apksigner sign --alignment-preserved \
     --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
     --ks <production keystore> --out Sentinel_<tag>_production.apk \
     Sentinel_<tag>_production-unsigned.apk
   apksigner verify --print-certs Sentinel_<tag>_production.apk
   ```

   The certificate must be `79655c78…d21894`. Use apksigner from build-tools
   35.0.0, as in the container.
5. **Independent rebuild.** A second signer rebuilds from the tag in the
   container and compares the signed APK with their own build and with CI's
   attested one:

   ```
   apksigcopier compare --unsigned Sentinel_<tag>_production.apk release-build-<tag>/Sentinel_<tag>_production-unsigned.apk
   ```

6. **Files.** From the signed APK, the source zip, the tag and the commit:

   ```
   tools/sentinel-release/sentinel-release sums --apk Sentinel_<tag>_production.apk --source-zip sentinel-android-<tag>-source.zip
   tools/sentinel-release/sentinel-release message --apk Sentinel_<tag>_production.apk --tag <tag> --commit <full commit hash>
   tools/sentinel-release/sentinel-release notice --changelog changelog.txt
   ```

   `Expires` is 180 days after `Issued`. Add `--signer-list changed` when
   the release changes the list, and `--security-fix yes` for a security fix.
7. **Threshold signatures.** Each signer runs
   `sentinel-release verify <dir> --prepare --git-dir .`, then signs
   `MESSAGE.txt` and `UPDATE-NOTICE.txt` in Ashigaru (PayNym → Sign message)
   and saves the two signature files. That makes 2 different signers, at least
   one of whom did step 5. The production signing owner can be one of the 2.
8. **Draft.** An org admin uploads the signed APK, `SHA256SUMS`,
   `MESSAGE.txt`, the notice and every signature file to the draft release CI
   created. The source zip is already there; if a signer's zip differs, stop and
   find out why before going on. Don't publish by hand.
9. **Release gate.** Run the **Release gate** workflow
   (`.github/workflows/release-gate.yml`) with the tag. It:
   - refuses anything but a stable tag and a draft release;
   - fails if the release has more than one APK, an APK not named
     `Sentinel_<tag>_production.apk`, a missing file, or any file not in the
     table above;
   - checks that `MESSAGE.txt` and the notice name this tag and the tag's
     commit;
   - runs `sentinel-release verify` with the updater's rules against the
     signer list in the tag, and also against the previous stable release's
     list if the release changes it;
   - runs `sentinel-release verify --prepare` to check the source zip against
     the tag.

   Run it first with **publish** off. When it passes, run it again with
   **publish** on. The publish job runs in the `release` environment (give it
   required reviewers), checks that the draft's assets haven't changed since
   they were verified, and publishes the release as the latest.
10. **Pages.** A PR to the site repo updates the download page and the
    `/updates/stable/` copies. Run `sentinel-release verify` against the PR's
    files before another maintainer approves it.
11. **Onion.** The mirror picks the release up within about an hour. Then run
    `sentinel-release verify <dir> --remote http://<onion>.onion` over Tor to
    check the bytes it serves.
12. **Hash log.** Append the release to `RELEASES.sha256` through a PR:

    ```
    python3 scripts/release_hash_log.py line --tag <tag> --commit <full commit hash> \
      --apk Sentinel_<tag>_production.apk --unsigned-sha256 <CI unsigned APK sha256> \
      --source-zip sentinel-android-<tag>-source.zip --sums SHA256SUMS --message MESSAGE.txt >> RELEASES.sha256
    python3 scripts/release_hash_log.py check RELEASES.sha256
    ```

    Lines are only ever appended. CI checks the file's format.

    If a file didn't exist for a release, its field is `none` instead of a
    hash. Only `unsigned-apk`, `source-zip`, `SHA256SUMS` and
    `MESSAGE.txt` may be `none`; `apk` always has a hash.

    The first entry is `V6.0.0`, which predates this process:

    - `apk` and `SHA256SUMS` are the published release assets.
    - `unsigned-apk` is the unsigned APK rebuilt from `de04d1d5` in the
      pinned container, and `source-zip` is the zip made from `V6.0.0` by
      `git archive` in the same rebuild. Neither was published or attested by
      CI, because neither existed as a release step yet.
    - `MESSAGE.txt` is `none`: V6.0.0 was signed with PGP, and there was no
      `MESSAGE.txt`.
13. **Release notes.** Name the signers, say how to verify with Ashigaru, and
    mention the optional `gh attestation verify` and `apksigcopier compare`
    steps.

## Release candidates

Push a `v<major>.<minor>.<patch>-dojobay.N` tag. CI publishes a pre-release
with the Sentinel Beta APK (a separate app, `com.samourai.sentinel.staging`,
signed with the CI Beta key), the source zip and `SHA256SUMS.txt`, and still
builds and attests the unsigned production APK as an artifact. Release
candidates get no `MESSAGE.txt` or notice, don't go through the gate, and
never appear in the stable update notice.

## Heartbeat

The notice expires 180 days after it's issued. About every 150 days without a
release:

1. Re-issue the current notice with new dates and nothing else changed:

   ```
   tools/sentinel-release/sentinel-release notice --reissue UPDATE-NOTICE.txt -o UPDATE-NOTICE.txt --force
   ```

2. Two signers check it with `sentinel-release verify --prepare` and sign it
   in Ashigaru.
3. Run `sentinel-release verify` on the release directory with the new notice
   and signature files.
4. Replace only `UPDATE-NOTICE.txt` and the `UPDATE-NOTICE-BIP47-SIGNATURE.*`
   files on the latest release. The APK, the source zip, `SHA256SUMS` and
   `MESSAGE.txt` never change.
5. Repeat steps 10 and 11 (Pages and onion).

The release gate only checks drafts, so a heartbeat is checked by hand in step 3.

## Changing the signer list

1. Two current signers sign the new list, in the same signed-message format.
2. A PR updates `docs/release-signers.md` and the site. Another maintainer
   approves it. The new list is also confirmed outside the repository (on the
   site, and on each signer's PayNym and profiles).
3. The next release pins the new list in the app. Its `MESSAGE.txt` and notice
   are signed by 2 signers from the **previous** list, because that's the list
   installed apps know, and its notice says `Signer list: changed`
   (`notice --signer-list changed`).
4. The release gate checks the release against both lists when they differ.
   The mirror and the release watch switch to the new list only after they've
   verified that release with the old one.

Lowering the threshold needs the team's explicit agreement. If 2 or more
signers' keys are lost or stolen, the in-app updater can't deliver the fix;
users update through Obtainium or a manual download, and that release pins a
new list confirmed by a new changeover message.
