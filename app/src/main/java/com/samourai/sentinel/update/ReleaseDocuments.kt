package com.samourai.sentinel.update

/** MAJOR.MINOR.PATCH within the versionCode limits of app/build.gradle. */
data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    /** The versionCode app/build.gradle packs for a release tag (no -dojobay.N sequence). */
    val versionCode: Long get() = major * 10_000_000L + minor * 100_000L + patch * 1_000L

    override fun compareTo(other: ReleaseVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString() = "$major.$minor.$patch"

    companion object {
        private fun number(s: String, maxDigits: Int): Int? {
            if (s.isEmpty() || s.length > maxDigits) return null
            if (s.length > 1 && s[0] == '0') return null
            for (c in s) if (c !in '0'..'9') return null
            return s.toInt()
        }

        fun parseOrNull(text: String): ReleaseVersion? {
            val parts = text.split('.')
            if (parts.size != 3) return null
            val major = number(parts[0], 3) ?: return null
            val minor = number(parts[1], 2) ?: return null
            val patch = number(parts[2], 2) ?: return null
            if (major > 200) return null
            return ReleaseVersion(major, minor, patch)
        }

        fun parse(text: String): ReleaseVersion =
            parseOrNull(text) ?: ReleaseError.DOCUMENT_FORMAT.fail("version isn't MAJOR.MINOR.PATCH")
    }
}

/**
 * A release tag. New releases use a lowercase v (v6.1.0). V6.0.0 keeps its
 * historical capital V. Release candidates (v6.1.0-dojobay.N) are
 * pre-releases and never stable updates.
 */
data class ReleaseTag(val version: ReleaseVersion, val historical: Boolean, val candidate: Int?) {
    val isStable: Boolean get() = candidate == null

    companion object {
        const val PREFIX = "v"
        const val HISTORICAL_PREFIX = "V"
        const val RC_SUFFIX = "-dojobay."

        fun parseOrNull(tag: String): ReleaseTag? {
            val historical = when {
                tag.startsWith(PREFIX) -> false
                tag.startsWith(HISTORICAL_PREFIX) -> true
                else -> return null
            }
            var rest = tag.substring(1)
            var candidate: Int? = null
            val rc = rest.indexOf(RC_SUFFIX)
            if (rc >= 0) {
                val n = rest.substring(rc + RC_SUFFIX.length)
                if (n.isEmpty() || n.length > 3 || n[0] == '0' || n.any { it !in '0'..'9' }) return null
                candidate = n.toInt()
                rest = rest.substring(0, rc)
            }
            val version = ReleaseVersion.parseOrNull(rest) ?: return null
            return ReleaseTag(version, historical, candidate)
        }

        /** Tag matches version, stable only, either v or the historical V (as the release tool accepts). */
        fun matchesVersion(tag: String, version: String): Boolean {
            val t = parseOrNull(tag) ?: return false
            return t.isStable && t.version.toString() == version
        }
    }
}

/** Strict UTC timestamps (YYYY-MM-DDTHH:MM:SSZ) without java.time, which needs API 26. */
object UtcTime {
    private fun digits(s: String, from: Int, n: Int): Int {
        var v = 0
        for (i in from until from + n) {
            val c = s[i]
            if (c !in '0'..'9') ReleaseError.DOCUMENT_FORMAT.fail("malformed time")
            v = v * 10 + (c - '0')
        }
        return v
    }

    /** Seconds since the epoch. */
    fun parse(s: String): Long {
        if (s.length != 20 || s[4] != '-' || s[7] != '-' || s[10] != 'T' || s[13] != ':' || s[16] != ':' || s[19] != 'Z') {
            ReleaseError.DOCUMENT_FORMAT.fail("malformed time")
        }
        val y = digits(s, 0, 4); val mo = digits(s, 5, 2); val d = digits(s, 8, 2)
        val h = digits(s, 11, 2); val mi = digits(s, 14, 2); val se = digits(s, 17, 2)
        val leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
        val dim = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        if (mo !in 1..12 || d < 1 || d > dim[mo - 1] || h > 23 || mi > 59 || se > 59) {
            ReleaseError.DOCUMENT_FORMAT.fail("invalid time")
        }
        return daysFromCivil(y, mo, d) * 86_400L + h * 3600L + mi * 60L + se
    }

    // Howard Hinnant's days_from_civil.
    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }
}

internal object Fields {
    const val REPO = "github.com/Sentinel-Watch-OSP/sentinel-android"

    fun isHex(s: String, n: Int) = s.length == n && s.all { it in '0'..'9' || it in 'a'..'f' }
    fun isCommit(s: String) = isHex(s, 40) || isHex(s, 64)

    /** [A-Za-z0-9][A-Za-z0-9._-]{0,maxRest} followed by suffix. */
    fun isFileName(s: String, suffix: String, maxRest: Int): Boolean {
        if (!s.endsWith(suffix)) return false
        val stem = s.substring(0, s.length - suffix.length)
        if (stem.isEmpty() || stem.length > maxRest + 1 || !isAsciiAlnum(stem[0])) return false
        return stem.all { isAsciiAlnum(it) || it == '.' || it == '_' || it == '-' }
    }

    private fun isAsciiAlnum(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    fun checkText(data: ByteArray, what: String, cap: Int): String {
        if (data.size > cap) ReleaseError.SIZE.fail("$what is over the cap")
        val text = StrictText.decode(data, what)
        if (text.isEmpty()) ReleaseError.DOCUMENT_FORMAT.fail("$what is empty")
        if (text.endsWith("\n")) ReleaseError.DOCUMENT_FORMAT.fail("$what must not end with a newline")
        for (line in StrictText.lines(text)) {
            if (line in ReleaseSignatures.ARMOR_LINES) ReleaseError.DOCUMENT_FORMAT.fail("$what contains an armor line")
            if (line.any { it.code < 0x20 || it.code == 0x7F }) ReleaseError.DOCUMENT_FORMAT.fail("$what contains a control character")
        }
        return text
    }

    fun parseFields(lines: List<String>, keys: List<String>, what: String): Map<String, String> {
        if (lines.size != keys.size) ReleaseError.DOCUMENT_FORMAT.fail("$what has the wrong number of fields")
        val out = LinkedHashMap<String, String>()
        for (i in keys.indices) {
            val key = keys[i]
            val prefix = "$key: "
            if (!lines[i].startsWith(prefix)) ReleaseError.DOCUMENT_FORMAT.fail("$what: expected $key")
            val value = lines[i].substring(prefix.length)
            if (value.isEmpty() || value != value.trim()) ReleaseError.DOCUMENT_FORMAT.fail("$what: $key is empty or padded")
            out[key] = value
        }
        return out
    }
}

/** MESSAGE.txt, the release attestation. Exactly these lines. */
data class ReleaseMessage(
    val repo: String,
    val version: String,
    val tag: String,
    val commit: String,
    val sumsSha256: String,
    val apkSha256: String,
    val certSha256: String,
) {
    companion object {
        const val FILE_NAME = "MESSAGE.txt"
        const val SIGNATURE_PREFIX = "RELEASE-BIP47-SIGNATURE"
        const val TITLE = "Sentinel release attestation"
        const val CAP = 4 * 1024
        val KEYS = listOf("Repo", "Version", "Tag", "Commit", "SHA256(SHA256SUMS)", "APK SHA256", "Signing cert SHA256")

        fun parse(data: ByteArray): ReleaseMessage {
            val lines = StrictText.lines(Fields.checkText(data, FILE_NAME, CAP))
            if (lines[0] != TITLE) ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME has the wrong title")
            val v = Fields.parseFields(lines.subList(1, lines.size), KEYS, FILE_NAME)
            ReleaseVersion.parse(v.getValue("Version"))
            if (!ReleaseTag.matchesVersion(v.getValue("Tag"), v.getValue("Version"))) {
                ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME: Tag doesn't match Version")
            }
            if (!Fields.isCommit(v.getValue("Commit"))) ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME: malformed Commit")
            for (k in listOf("SHA256(SHA256SUMS)", "APK SHA256", "Signing cert SHA256")) {
                if (!Fields.isHex(v.getValue(k), 64)) ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME: malformed $k")
            }
            return ReleaseMessage(
                v.getValue("Repo"), v.getValue("Version"), v.getValue("Tag"), v.getValue("Commit"),
                v.getValue("SHA256(SHA256SUMS)"), v.getValue("APK SHA256"), v.getValue("Signing cert SHA256"),
            )
        }
    }
}

/** UPDATE-NOTICE.txt, the signed update notice. Strict field order, changelog last. */
data class UpdateNotice(
    val repo: String,
    val channel: String,
    val version: String,
    val tag: String,
    val commit: String,
    val messageSha256: String,
    val apkFile: String,
    val apkBytes: Long,
    val issued: String,
    val expires: String,
    val securityFix: Boolean,
    val minimumSupportedVersion: String,
    val signerListChanged: Boolean,
    val changelog: List<String>,
) {
    val issuedEpochSeconds: Long get() = UtcTime.parse(issued)
    val expiresEpochSeconds: Long get() = UtcTime.parse(expires)
    val releaseVersion: ReleaseVersion get() = ReleaseVersion.parse(version)

    companion object {
        const val FILE_NAME = "UPDATE-NOTICE.txt"
        const val SIGNATURE_PREFIX = "UPDATE-NOTICE-BIP47-SIGNATURE"
        const val TITLE = "Sentinel update notice"
        const val CAP = 16 * 1024
        const val CHANGELOG_MAX_LINES = 20
        const val CHANGELOG_MAX_CHARS = 1500
        const val VALIDITY_SECONDS = 180L * 86_400L
        val KEYS = listOf(
            "Repo", "Channel", "Version", "Tag", "Commit", "SHA256(MESSAGE.txt)", "APK file", "APK bytes",
            "Issued", "Expires", "Security fix", "Minimum supported version", "Signer list",
        )

        /**
         * C1 controls (U+0080 to U+009F, NEL included) and bidi controls can
         * make the changelog read differently from the signed bytes, so the
         * changelog refuses them, as the release tool does.
         */
        fun isRefusedInChangelog(c: Char): Boolean =
            c in '\u0080'..'\u009F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' ||
                c == '\u200E' || c == '\u200F' || c == '\u061C'

        fun parseChangelog(lines: List<String>): List<String> {
            if (lines.isEmpty()) ReleaseError.DOCUMENT_FORMAT.fail("the changelog needs at least one line")
            if (lines.size > CHANGELOG_MAX_LINES) ReleaseError.DOCUMENT_FORMAT.fail("the changelog is too long")
            if (lines.joinToString("\n").length > CHANGELOG_MAX_CHARS) ReleaseError.DOCUMENT_FORMAT.fail("the changelog is too long")
            for (line in lines) {
                if (!line.startsWith("- ") || line.substring(2).isBlank() || line != line.trimEnd()) {
                    ReleaseError.DOCUMENT_FORMAT.fail("changelog lines must be '- text'")
                }
                if (line.any { isRefusedInChangelog(it) }) ReleaseError.DOCUMENT_FORMAT.fail("the changelog contains a C1 or bidi control")
            }
            return lines
        }

        fun parse(data: ByteArray): UpdateNotice {
            val lines = StrictText.lines(Fields.checkText(data, FILE_NAME, CAP))
            if (lines[0] != TITLE) ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME has the wrong title")
            if (lines.size < 1 + KEYS.size) ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME is missing fields")
            val v = Fields.parseFields(lines.subList(1, 1 + KEYS.size), KEYS, FILE_NAME)
            val rest = lines.subList(1 + KEYS.size, lines.size)
            if (rest.isEmpty() || rest[0] != "Changelog:") ReleaseError.DOCUMENT_FORMAT.fail("expected Changelog:")
            val changelog = parseChangelog(rest.subList(1, rest.size))
            if (v.getValue("Channel") != "stable") ReleaseError.DOCUMENT_FORMAT.fail("unknown channel")
            val version = ReleaseVersion.parse(v.getValue("Version"))
            if (!ReleaseTag.matchesVersion(v.getValue("Tag"), v.getValue("Version"))) {
                ReleaseError.DOCUMENT_FORMAT.fail("$FILE_NAME: Tag doesn't match Version")
            }
            if (!Fields.isCommit(v.getValue("Commit"))) ReleaseError.DOCUMENT_FORMAT.fail("malformed Commit")
            if (!Fields.isHex(v.getValue("SHA256(MESSAGE.txt)"), 64)) ReleaseError.DOCUMENT_FORMAT.fail("malformed SHA256(MESSAGE.txt)")
            if (!Fields.isFileName(v.getValue("APK file"), ".apk", 99)) ReleaseError.DOCUMENT_FORMAT.fail("malformed APK file")
            val bytesText = v.getValue("APK bytes")
            if (bytesText.isEmpty() || bytesText.length > 12 || bytesText[0] == '0' || bytesText.any { it !in '0'..'9' }) {
                ReleaseError.DOCUMENT_FORMAT.fail("APK bytes must be a positive integer")
            }
            val issued = UtcTime.parse(v.getValue("Issued"))
            val expires = UtcTime.parse(v.getValue("Expires"))
            if (!(issued < expires && expires <= issued + VALIDITY_SECONDS)) {
                ReleaseError.DOCUMENT_FORMAT.fail("Expires must be after Issued and at most 180 days later")
            }
            val fix = when (v.getValue("Security fix")) {
                "yes" -> true
                "no" -> false
                else -> ReleaseError.DOCUMENT_FORMAT.fail("Security fix must be yes or no")
            }
            if (ReleaseVersion.parse(v.getValue("Minimum supported version")) > version) {
                ReleaseError.DOCUMENT_FORMAT.fail("Minimum supported version is above Version")
            }
            val changed = when (v.getValue("Signer list")) {
                "changed" -> true
                "unchanged" -> false
                else -> ReleaseError.DOCUMENT_FORMAT.fail("Signer list must be unchanged or changed")
            }
            return UpdateNotice(
                v.getValue("Repo"), v.getValue("Channel"), v.getValue("Version"), v.getValue("Tag"), v.getValue("Commit"),
                v.getValue("SHA256(MESSAGE.txt)"), v.getValue("APK file"), bytesText.toLong(),
                v.getValue("Issued"), v.getValue("Expires"), fix, v.getValue("Minimum supported version"), changed, changelog,
            )
        }
    }
}

/** SHA256SUMS: sorted sha256sum lines for exactly one APK and one source zip. */
object Sha256Sums {
    const val FILE_NAME = "SHA256SUMS"
    const val CAP = 4 * 1024

    fun sourceZipName(tag: String) = "sentinel-android-" + tag + "-source.zip"

    private fun isSourceZip(name: String): Boolean {
        val p = "sentinel-android-"
        val s = "-source.zip"
        if (!name.startsWith(p) || !name.endsWith(s) || name.length <= p.length + s.length + 1) return false
        val tag = name.substring(p.length, name.length - s.length)
        if (tag[0] != 'v' && tag[0] != 'V') return false
        val parts = tag.substring(1).split('.')
        return parts.size == 3 && parts.all { part -> part.isNotEmpty() && part.all { c -> c in '0'..'9' } }
    }

    fun parse(data: ByteArray): Map<String, String> {
        if (data.size > CAP) ReleaseError.SIZE.fail("SHA256SUMS is over the cap")
        if (data.any { it < 0 }) ReleaseError.SUMS_FORMAT.fail("SHA256SUMS must be ASCII")
        val text = String(data, Charsets.US_ASCII)
        if (text.indexOf('\r') >= 0) ReleaseError.LINE_ENDINGS.fail("SHA256SUMS contains a carriage return")
        if (!text.endsWith("\n") || text.endsWith("\n\n")) ReleaseError.SUMS_FORMAT.fail("SHA256SUMS must end with one newline")
        val entries = LinkedHashMap<String, String>()
        for (line in text.substring(0, text.length - 1).split('\n')) {
            if (line.length < 67 || line[64] != ' ' || line[65] != ' ') ReleaseError.SUMS_FORMAT.fail("malformed SHA256SUMS line")
            val hash = line.substring(0, 64)
            val name = line.substring(66)
            if (!Fields.isHex(hash, 64) || !Fields.isFileName(name, "", 119)) ReleaseError.SUMS_FORMAT.fail("malformed SHA256SUMS line")
            if (entries.containsKey(name)) ReleaseError.SUMS_FORMAT.fail("duplicate entry")
            entries[name] = hash
        }
        if (entries.keys.toList() != entries.keys.sorted()) ReleaseError.SUMS_FORMAT.fail("entries must be sorted")
        val apks = entries.keys.filter { it.endsWith(".apk") }
        if (apks.size != 1 || !Fields.isFileName(apks[0], ".apk", 99)) {
            (if (apks.size > 1) ReleaseError.EXTRA_APK else ReleaseError.SUMS_FORMAT).fail("SHA256SUMS must list exactly one APK")
        }
        val zips = entries.keys.filter { isSourceZip(it) }
        if (zips.size != 1 || entries.size != 2) ReleaseError.SUMS_FORMAT.fail("SHA256SUMS must list the APK and one source zip")
        return entries
    }

    fun apkEntry(entries: Map<String, String>) = entries.keys.first { it.endsWith(".apk") }
    fun zipEntry(entries: Map<String, String>) = entries.keys.first { isSourceZip(it) }
}
