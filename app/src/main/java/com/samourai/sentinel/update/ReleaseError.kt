package com.samourai.sentinel.update

/**
 * Why a release check failed. The codes are the ones the release tool and
 * the shared vectors in test-vectors/release-signing use, so every
 * implementation agrees on why something fails, not just that it fails.
 * The message is fixed local text: no payload text is echoed.
 */
class ReleaseException(val code: ReleaseError, message: String) : Exception(message)

enum class ReleaseError(val code: String) {
    SIZE("size"),
    ENCODING("encoding"),
    LINE_ENDINGS("line-endings"),
    ARMOR("armor"),
    LAYOUT("layout"),
    DOCUMENT_MISMATCH("document-mismatch"),
    UNKNOWN_CODE("unknown-code"),
    SIGNER_MISMATCH("signer-mismatch"),
    ADDRESS_MISMATCH("address-mismatch"),
    SIGNATURE_ENCODING("signature-encoding"),
    BAD_HEADER("bad-header"),
    BAD_SIGNATURE("bad-signature"),
    THRESHOLD("threshold"),
    DOCUMENT_FORMAT("document-format"),
    SIGNER_LIST("signer-list"),
    REPO("repo"),
    CHANNEL("channel"),
    EXPIRED("expired"),
    NOT_YET_VALID("not-yet-valid"),
    ISSUED_OLDER("issued-older"),
    VERSION_LOWER("version-lower"),
    VERSION_NOT_NEWER("version-not-newer"),
    MESSAGE_HASH("message-hash"),
    SUMS_HASH("sums-hash"),
    SUMS_FORMAT("sums-format"),
    CHAIN_MISMATCH("chain-mismatch"),
    APK_HASH("apk-hash"),
    APK_SIZE("apk-size"),
    APK_FORMAT("apk-format"),
    APK_PACKAGE("apk-package"),
    APK_VERSION_CODE("apk-version-code"),
    CERT("cert"),
    ROTATION_UNSUPPORTED("rotation-unsupported"),
    EXTRA_APK("extra-apk"),
    MISSING_FILE("missing-file"),
    /** App only: the notice's tag or file name doesn't fit the download URL rule. */
    URL_RULE("url-rule");

    fun fail(message: String): Nothing = throw ReleaseException(this, message)
}
