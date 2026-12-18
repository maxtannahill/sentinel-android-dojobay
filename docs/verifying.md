# Verifying a Sentinel release

A watch-only wallet cannot lose your coins, but a tampered one can show you a
receive address that is not yours. Checking a download takes a few minutes and
is worth doing at least for the first install; after that, Android itself
refuses any upgrade not signed with the same certificate.

There are two independent checks, and they answer different questions:

1. **The PGP signature on `SHA256SUMS`** proves the maintainers published this
   exact file. It is checked on a computer, before installing.
2. **The APK signing certificate** proves the app was signed with the same key
   as every earlier Sentinel. It can be checked on a computer with `apksigner`
   or on the phone with AppVerifier.

Neither proves the APK was built from the published source. The SHA-256 of a
signed APK will not match an unsigned rebuild. To compare them, follow
[Reproducible builds](#reproducible-builds) below.

## What you need

From the [release page](https://github.com/Sentinel-Watch-OSP/sentinel-android/releases/latest),
download all three files into one folder:

- `Sentinel_VX.Y.Z_production.apk`
- `SHA256SUMS`
- `SHA256SUMS.asc`

You also need GnuPG (`gpg`). On Linux it is usually installed already; on macOS
use GPG Suite or `brew install gnupg`; on Windows use Gpg4win and run the
commands in its command prompt.

## 1. Get the key and check its fingerprint

The key is not stored in this repository or on the release page. Fetch it from
the public keyserver, so the key and the files it signs come from different
places:

```
gpg --keyserver hkps://keyserver.ubuntu.com --recv-keys 01FEE827374CDE450791DC311077741E06A8C385
```

If that fails (some networks block the keyserver port), download it over HTTPS
instead. The same link works in a browser:

```
curl -o sentinel-release.asc "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x01FEE827374CDE450791DC311077741E06A8C385"
gpg --import sentinel-release.asc
```

Then check the fingerprint:

```
gpg --fingerprint 01FEE827374CDE450791DC311077741E06A8C385
```

The output must show this fingerprint, character for character:

```
01FE E827 374C DE45 0791 DC31 1077 741E 06A8 C385
```

Compare it with the copy on <https://sentinel.watch>. If an attacker had
replaced the key on the keyserver, they would have to replace that too.

This is wanderingking072's key. Its user ID is `WanderingKing072`, with no
email address. An older user ID with a `samourai.is` email also shows, marked
as revoked; that is expected. It is still the right key, the same one that signed V5.1.0, V5.1.1, V5.1.1a,
V5.1.2 and V5.2.0. **The fingerprint is what you check**; a user ID is only a label that
anyone can put on any key.

## 2. Check the signature

```
gpg --verify SHA256SUMS.asc SHA256SUMS
```

You want output that includes these lines:

```
gpg: Good signature from "WanderingKing072"
Primary key fingerprint: 01FE E827 374C DE45 0791 DC31 1077 741E 06A8 C385
```

The line that matters is `Primary key fingerprint:`. It must match the
fingerprint from step 1, character for character. The name in `Good signature
from` is only a label; anyone can put any name on a key.

GnuPG will also print:

```
gpg: WARNING: This key is not certified with a trusted signature!
```

That warning is normal. It means you have not personally signed the key in
your keyring, not that anything is wrong. Checking the fingerprint in step 1,
and again on the `Primary key fingerprint:` line here, is what replaces that.

`BAD signature`, or a signature from any other key, means stop: do not install
the APK, and please report it as [SECURITY.md](../SECURITY.md) describes.

## 3. Check the APK against the signed hash

```
sha256sum -c SHA256SUMS
```

On macOS, use `shasum -a 256 -c SHA256SUMS`. On Windows PowerShell, run
`Get-FileHash Sentinel_VX.Y.Z_production.apk` and compare the hash with the one inside
`SHA256SUMS` by eye.

You want:

```
Sentinel_VX.Y.Z_production.apk: OK
```

`FAILED` means the APK you have is not the one that was signed. Download it
again; if it still fails, do not install it. If you renamed the APK, the check
will also fail; use the file name from the release page, as listed in
`SHA256SUMS`.

## 4. Check the APK signing certificate (optional, recommended)

Every Android app is signed with a certificate, and Android will only upgrade
an app with one signed by the same certificate. Checking it once tells you
this is the same Sentinel line you may already have installed.

Every official release since V5.1.0 (V5.1.0, V5.1.1, V5.1.1a, V5.1.2 and
V5.2.0, checked with `apksigner`) has one signer, with this certificate:

| | |
|---|---|
| Subject | `C=N/A, ST=N/A, L=N/A, O=N/A, OU=N/A, CN=Wandering King 072` |
| Certificate SHA-256 | `79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894` |
| Public key SHA-256 | `d9b851b9ac9ceb4f043e6a3ba90a7217e7552c1a3e996b65735b7f480d86de0e` |
| Signature schemes (V5.2.0) | v1 (JAR) and v2; v3, v3.1 and v4 were not used |

The **certificate SHA-256** is the value to compare. It is the one Obtainium
and AppVerifier use. The same value in the colon-separated form AppVerifier
displays:

```
79:65:5C:78:08:15:89:E2:56:D0:98:F7:37:D3:2B:54:78:8B:FF:1A:D1:D8:F6:6B:13:1A:6A:53:16:D2:18:94
```

The public key SHA-256 is given for completeness; it identifies the key inside
the certificate, and some tools show it instead.

### On a computer, with apksigner

`apksigner` ships with the Android SDK build tools
(`$ANDROID_HOME/build-tools/<version>/apksigner`).

```
apksigner verify --verbose --print-certs Sentinel_VX.Y.Z_production.apk
```

For a genuine release the output includes these lines (others, such as the
SHA-1 and MD5 digests, are left out here). This is the real output shape from
V5.2.0. The exact scheme lines can vary with the tools used to sign: a later
release may omit the v1 line, or may print `Verified using v3 scheme …: false`
(and the v3.1 and v4 lines). Compare the certificate SHA-256, not the scheme
lines.

```
Verifies
Verified using v1 scheme (JAR signing): true
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): false
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Verified using v4 scheme (APK Signature Scheme v4): false
Number of signers: 1
Signer #1 certificate DN: C=N/A, ST=N/A, L=N/A, O=N/A, OU=N/A, CN=Wandering King 072
Signer #1 certificate SHA-256 digest: 79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894
Signer #1 public key SHA-256 digest: d9b851b9ac9ceb4f043e6a3ba90a7217e7552c1a3e996b65735b7f480d86de0e
```

The line that matters is `Signer #1 certificate SHA-256 digest:`. It must
match the value above exactly, and there must be exactly one signer. The
certificate DN includes empty `C=`, `ST=`, `L=`, `O=` and `OU=` fields before
the CN; that is expected. Leave out `--verbose` and you still get the
certificate lines, just not the scheme lines. Older build tools may not print
the public key line; that is fine.

### On the phone, with AppVerifier

[AppVerifier](https://github.com/soupslurpr/AppVerifier) checks an installed
app's certificate against a value you paste in. After installing Sentinel,
copy the package name and hash below, open AppVerifier, and use "Verify from
clipboard":

```
com.samourai.sentinel
79:65:5C:78:08:15:89:E2:56:D0:98:F7:37:D3:2B:54:78:8B:FF:1A:D1:D8:F6:6B:13:1A:6A:53:16:D2:18:94
```

AppVerifier should report the app as verified. If it shows a different hash,
the installed app was not signed by this project.

Obtainium users can rely on Android's own check from then on: an update signed
with a different certificate will fail to install.

### Samourai-era builds use a different certificate

Builds from before V5.1.0 were signed by Samourai, with a key this project does
not have. Their certificate will not match the one above, and Android will
refuse to install a current release over one of them. That is expected, and it
is the one case where you uninstall first: export a backup, uninstall, install
the verified new APK, and import the backup.

From V5.1.0 onwards, every release has the same certificate. If one does not,
do not install it.

## Older releases

Only V5.2.0 and later releases publish `SHA256SUMS` and `SHA256SUMS.asc` on the
GitHub release page, so the three-file steps above apply from V5.2.0 onwards.

V5.1.0, V5.1.1, V5.1.1a and V5.1.2 were published with the APK alone. A
separate signed message was first published in the now-archived
`APKs-Sentinel` repository. Those GitHub release pages still have only the
APK, not `SHA256SUMS` or `SHA256SUMS.asc`. For those releases you can still
check the APK signing certificate with `apksigner` or AppVerifier, as in
step 4; the certificate SHA-256 must be the same value given above.

The APK file names on older releases keep their original names (for example
`Sentinel_V5.1.2_production.apk`), because renaming a published file would
break existing download links and Obtainium sources.

## Reproducible builds

The official APK is signed, so its SHA-256 will not match a build from your
machine. To check that a release was built from the tagged source, build the
unsigned production APK from the same tag and compare the two with
[apksigcopier](https://github.com/obfusk/apksigcopier) (1.1 or later), which
ignores the signature and checks everything else byte for byte.

Tags look like `v6.1.0`; `<tag>` below stands for the release's tag.
[reproducible-builds.md](reproducible-builds.md) explains the build
environment and what is and isn't covered.

### Rebuild in the pinned container

You need git, and podman or docker. From a clone of
<https://github.com/Sentinel-Watch-OSP/sentinel-android>:

```
git fetch --tags
scripts/release-build.sh v6.1.0
apksigcopier compare --unsigned Sentinel_v6.1.0_production.apk release-build-v6.1.0/Sentinel_v6.1.0_production-unsigned.apk
```

The script builds the APK in a new container from the tag and prints the
SHA-256 of the unsigned APK and the source zip. No output from
`apksigcopier` and exit code 0 means the APKs match apart from the
signature. `--unsigned` tells apksigcopier that the second APK has no
signature. Without it you get `Missing META-INF/MANIFEST.MF`.

The script has to be run from a checkout that contains it. To check a release
whose tag predates the script (V6.0.0, for example), run it from a newer
checkout; it builds whichever tag you name.

You can also build without the container:

```
git checkout <tag>
./gradlew :app:assembleProductionRelease -Psentinel.versionName=<tag without the leading v>
```

Leave the release-signing environment variables unset (`CI_RELEASE_KEYSTORE`,
`ANDROID_RELEASE_STORE_PASSWORD`, `ANDROID_RELEASE_KEY_ALIAS` and
`ANDROID_RELEASE_KEY_PASSWORD`), so Gradle writes an unsigned APK to
`app/build/outputs/apk/production/release/app-production-release-unsigned.apk`.
Use the same toolchain as the container: Temurin JDK 21.0.8+9, the Gradle
version in the tag's wrapper, Android SDK platform 35 and build-tools 34.0.0.
A mismatch outside the container can come from a different JDK or build
environment; it isn't by itself proof of tampering.

Check out the exact commit the release was built from. The APK records it in
`META-INF/version-control-info.textproto`, so a build of a different commit
with the same code still differs:

```
unzip -p Sentinel_<tag>_production.apk META-INF/version-control-info.textproto
```

### Compare with the CI build (optional)

For each release tag, CI builds the same unsigned production APK and attests
it with GitHub's build provenance. The attested APK is a workflow artifact,
not a release asset. It isn't meant to be installed. If you download it, you
can check where it came from:

```
gh attestation verify Sentinel_v6.1.0_production-unsigned.apk --repo Sentinel-Watch-OSP/sentinel-android
apksigcopier compare --unsigned Sentinel_v6.1.0_production.apk Sentinel_v6.1.0_production-unsigned.apk
```

The attestation proves which workflow, commit and runner built that file. It
doesn't prove who published the release; the release signatures do that. It
also needs a GitHub account and contacts GitHub and Sigstore, which the app
never does. Rebuilding yourself is the stronger check, because it doesn't
depend on GitHub's runners.

### Check the source zip

Each release has a source zip, made with `git archive` from the tag. Its
SHA-256 is in `SHA256SUMS`. To check it against the tag by hand:

```
unzip -q sentinel-android-<tag>-source.zip
git clone --branch <tag> https://github.com/Sentinel-Watch-OSP/sentinel-android.git checkout
diff -r --exclude=.git checkout sentinel-android-<tag>
```

No output means the zip holds exactly the tagged files. `scripts/release-build.sh`
also writes the zip, and it gets the same bytes as the release zip when it is
run from the same tag with the same container.

### V6.0.0

V6.0.0 was built from commit `de04d1d51d242e41610fb67e68b657fc6416ab2a` and
signed with `apksigner sign` without `--alignment-preserved`. apksigner then
rewrites the padding in front of every stored file (an alignment extra field
instead of zero bytes). No file inside the APK changes, but
`apksigcopier compare --unsigned` reports `CHUNKED_SHA256 digest mismatch`.

To check V6.0.0, first put your unsigned build through the same apksigner
step with a throwaway key, then compare. Use `apksigner` from build-tools
35.0.0; build-tools 34.0.0 pads differently. The container has it on its
`PATH`.

```
scripts/release-build.sh --commit de04d1d51d242e41610fb67e68b657fc6416ab2a V6.0.0
keytool -genkeypair -keystore throwaway.jks -storepass throwaway -keypass throwaway -alias key0 -keyalg RSA -keysize 3072 -validity 10000 -dname CN=throwaway
apksigner sign --ks throwaway.jks --ks-pass pass:throwaway --ks-key-alias key0 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false --out realigned-throwaway.apk release-build-V6.0.0/Sentinel_V6.0.0_production-unsigned.apk
apksigcopier compare Sentinel_V6.0.0_production.apk realigned-throwaway.apk
```

No `--unsigned` here: apksigcopier removes the throwaway signature, copies the
release signature on and verifies it. Exit code 0 means they match.

The unsigned V6.0.0 APK from the container has this SHA-256:

```
5e4080d2bba193b612b5145d9e0c12dad2391355c9b9c3efc213275b3ff977dc  Sentinel_V6.0.0_production-unsigned.apk
```

Releases after V6.0.0 are signed with `apksigner sign --alignment-preserved`,
so the plain `apksigcopier compare --unsigned` step above works for them.
