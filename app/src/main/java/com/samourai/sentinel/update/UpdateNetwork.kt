package com.samourai.sentinel.update

import com.samourai.sentinel.ui.dojo.TorIsolatedSocks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * The onion mirror's address. None is compiled in yet: the address, its
 * key backup and monitoring are still open in ADR 0002. With no valid v3
 * onion here the updater never checks and never starts Tor for a check.
 */
object UpdateMirror {
    const val ONION_HOST = ""

    fun configuredHost(value: String = ONION_HOST): String? = value.takeIf { ReleaseUrls.isOnionHost(it) }
}

/** One GET from the mirror. */
sealed class Fetch {
    class Ok(val bytes: ByteArray) : Fetch()
    object NotFound : Fetch()
    object Unreachable : Fetch()
    object HttpError : Fetch()
    object TooLarge : Fetch()
}

interface ReleaseSource {
    suspend fun get(path: String, maxBytes: Int): Fetch
}

/** Every request carries only this, plus OkHttp's Host, Connection and Accept-Encoding. */
object UpdateHttp {
    /** Fixed and generic: no app name or version (spec 8.2). */
    const val USER_AGENT = "Mozilla/5.0"
    const val TIMEOUT_SECONDS = 120L

    /** One whole APK download, however slowly the mirror sends; the release tool uses the same deadline. */
    const val DOWNLOAD_DEADLINE_SECONDS = 600L

    /** The longest a download may go with no bytes moving. A partial file is resumed next time. */
    const val DOWNLOAD_IDLE_SECONDS = 120L

    fun request(url: String): Request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()

    /**
     * Tor only: the socket factory reaches Tor's SOCKS port and nothing
     * else, its Dns never resolves, no proxy of OkHttp's own, no redirects.
     */
    fun client(isolation: TorIsolatedSocks, timeoutSeconds: Long = TIMEOUT_SECONDS): OkHttpClient =
        torBuilder(isolation)
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()

    /**
     * The APK download's own client. An APK over Tor can take longer than
     * the check's 120 s per call, so it gets a 600 s overall deadline and
     * an idle limit on reads and writes instead.
     */
    fun downloadClient(isolation: TorIsolatedSocks): OkHttpClient =
        torBuilder(isolation)
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_IDLE_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(DOWNLOAD_IDLE_SECONDS, TimeUnit.SECONDS)
            .callTimeout(DOWNLOAD_DEADLINE_SECONDS, TimeUnit.SECONDS)
            .build()

    private fun torBuilder(isolation: TorIsolatedSocks): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(isolation.dns)
            .socketFactory(isolation.socketFactory)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)

    /** Reads at most maxBytes; one more byte is TooLarge. */
    fun readCapped(response: Response, maxBytes: Int): Fetch = response.use { r ->
        when {
            r.code == 404 -> Fetch.NotFound
            r.code != 200 -> Fetch.HttpError
            else -> {
                val body = r.body ?: return@use Fetch.HttpError
                val declared = body.contentLength()
                if (declared > maxBytes) return@use Fetch.TooLarge
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                val input = body.byteStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) return@use Fetch.TooLarge
                    out.write(buf, 0, n)
                }
                Fetch.Ok(out.toByteArray())
            }
        }
    }
}

/**
 * The onion mirror over Sentinel's Tor, on the updater's own isolation
 * token (its own circuits, apart from wallet, Dojo and PayNym traffic).
 * The host is fixed at construction; paths come from [ReleaseUrls]. A
 * stalled connection gets one retry with fresh credentials, as Community
 * Dojos does. There is no other host to fall back to.
 *
 * [isolationToken] starts the source on a token already in use: the
 * download passes the token its check ended on, so the APK comes over the
 * same circuits as the files it was checked against.
 */
class OnionReleaseSource(
    private val host: String,
    private val proxy: () -> Proxy?,
    private val clientFor: (TorIsolatedSocks) -> OkHttpClient = { UpdateHttp.client(it) },
    isolationToken: String? = null,
    private val downloadClientFor: (TorIsolatedSocks) -> OkHttpClient = { UpdateHttp.downloadClient(it) },
) : ReleaseSource {
    private var startToken: String? = isolationToken
    private var isolation: TorIsolatedSocks? = null

    /** The token the last request went out on, for the download to reuse. */
    val isolationToken: String? get() = isolation?.isolationToken

    init {
        ReleaseUrls.url(host, "/")
    }

    private fun isolationFor(p: Proxy, fresh: Boolean): TorIsolatedSocks {
        val reuse = startToken
        val current = isolation
        val next = when {
            !fresh && current != null -> current
            !fresh && reuse != null -> TorIsolatedSocks.fromProxy(p, reuse)
            else -> TorIsolatedSocks.fromProxy(p)
        }
        startToken = null
        isolation = next
        return next
    }

    private fun currentClient(fresh: Boolean): OkHttpClient? {
        val p = proxy() ?: return null
        return clientFor(isolationFor(p, fresh))
    }

    /** The APK download's client (no 120 s call limit), on the same isolation token as the check. */
    fun downloadClient(): OkHttpClient? {
        val p = proxy() ?: return null
        return downloadClientFor(isolationFor(p, false))
    }

    fun url(path: String) = ReleaseUrls.url(host, path)

    override suspend fun get(path: String, maxBytes: Int): Fetch = withContext(Dispatchers.IO) {
        val url = url(path)
        for (attempt in 1..2) {
            val client = currentClient(fresh = attempt > 1) ?: return@withContext Fetch.Unreachable
            try {
                return@withContext UpdateHttp.readCapped(client.newCall(UpdateHttp.request(url)).execute(), maxBytes)
            } catch (e: IOException) {
                // fall through to the one retry on a fresh circuit
            }
        }
        Fetch.Unreachable
    }
}

/** The mirror couldn't be reached, or answered with something other than the files. */
class MirrorUnreachableException : Exception("mirror unreachable")

/**
 * Fetches the files of one check: at most 9 small GETs at fixed paths,
 * the same for every user, 64 KiB in total.
 */
object UpdateFetcher {
    const val TOTAL_CAP = 64 * 1024

    suspend fun fetch(source: ReleaseSource, signers: ReleaseSignerList): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var budget = TOTAL_CAP

        suspend fun get(name: String, path: String, cap: Int, optional: Boolean) {
            when (val f = source.get(path, minOf(cap, budget))) {
                is Fetch.Ok -> {
                    budget -= f.bytes.size
                    files[name] = f.bytes
                }
                Fetch.NotFound -> if (!optional) throw MirrorUnreachableException()
                Fetch.TooLarge -> ReleaseError.SIZE.fail("$name is over its cap")
                Fetch.Unreachable, Fetch.HttpError -> throw MirrorUnreachableException()
            }
        }

        get(UpdateNotice.FILE_NAME, ReleaseUrls.noticePath(), UpdateNotice.CAP, optional = false)
        for (s in signers.signers) {
            val name = ReleaseVerifier.signatureFileName(UpdateNotice.SIGNATURE_PREFIX, s.id)
            get(name, ReleaseUrls.noticeSignaturePath(s.id), ReleaseSignatures.SIGNATURE_FILE_CAP, optional = true)
        }
        // The tag and file name decide the next paths, so they must fit the URL rule first.
        val notice = UpdateNotice.parse(files.getValue(UpdateNotice.FILE_NAME))
        ReleaseUrls.checkRelease(notice)
        val tag = notice.tag
        get(ReleaseMessage.FILE_NAME, ReleaseUrls.releasePath(tag, ReleaseMessage.FILE_NAME), ReleaseMessage.CAP, optional = false)
        for (s in signers.signers) {
            val name = ReleaseVerifier.signatureFileName(ReleaseMessage.SIGNATURE_PREFIX, s.id)
            get(name, ReleaseUrls.releasePath(tag, name), ReleaseSignatures.SIGNATURE_FILE_CAP, optional = true)
        }
        get(Sha256Sums.FILE_NAME, ReleaseUrls.releasePath(tag, Sha256Sums.FILE_NAME), Sha256Sums.CAP, optional = false)
        return files
    }
}

/** What a check tells the user (spec 8.11), one per failure. */
enum class CheckOutcome {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    TOR_NOT_CONNECTED,
    MIRROR_UNREACHABLE,
    COULD_NOT_CONFIRM,
    SIGNATURE_FAILED,
    UNLISTED_SIGNER,
    DIFFERENT_CERT,
    DOWNLOAD_MISMATCH,
    /** The APK download was cut off (a timeout, the deadline or a dropped connection). The partial file is kept. */
    DOWNLOAD_INTERRUPTED,
    INSTALL_CANCELLED,
}

/** What a failed APK download leads to. */
object DownloadFailure {
    /**
     * A [ReleaseException] means the bytes broke a release rule (too large):
     * the file is gone and the download didn't match. Any other I/O failure
     * (the idle timeout, the overall deadline, a dropped connection, a short
     * body) only interrupted it: [ApkDownloader] keeps the partial file and
     * continues it with a Range request on the next try.
     */
    fun outcome(e: Exception): CheckOutcome = when (e) {
        is ReleaseException -> CheckOutcome.DOWNLOAD_MISMATCH
        is IOException -> CheckOutcome.DOWNLOAD_INTERRUPTED
        else -> throw e
    }
}

object UpdateChecker {

    class Result(val outcome: CheckOutcome, val verified: ReleaseVerifier.Verified? = null)

    fun outcomeFor(code: ReleaseError, files: Map<String, ByteArray>, signers: ReleaseSignerList): CheckOutcome = when (code) {
        ReleaseError.EXPIRED, ReleaseError.NOT_YET_VALID -> CheckOutcome.COULD_NOT_CONFIRM
        // A mirror serving an older notice or release than one already accepted.
        ReleaseError.ISSUED_OLDER, ReleaseError.VERSION_LOWER -> CheckOutcome.COULD_NOT_CONFIRM
        ReleaseError.VERSION_NOT_NEWER -> CheckOutcome.UP_TO_DATE
        // A rotated release is signed by another key than the one installed.
        ReleaseError.CERT, ReleaseError.ROTATION_UNSUPPORTED -> CheckOutcome.DIFFERENT_CERT
        ReleaseError.THRESHOLD -> if (hasUnlistedSigner(files, signers)) CheckOutcome.UNLISTED_SIGNER else CheckOutcome.SIGNATURE_FAILED
        else -> CheckOutcome.SIGNATURE_FAILED
    }

    private fun hasUnlistedSigner(files: Map<String, ByteArray>, signers: ReleaseSignerList): Boolean {
        val notice = files[UpdateNotice.FILE_NAME]?.let { String(it, Charsets.UTF_8) }
        val message = files[ReleaseMessage.FILE_NAME]?.let { String(it, Charsets.UTF_8) }
        for ((name, data) in files) {
            val doc = when {
                name.startsWith(UpdateNotice.SIGNATURE_PREFIX + ".") -> notice
                name.startsWith(ReleaseMessage.SIGNATURE_PREFIX + ".") -> message
                else -> null
            } ?: continue
            try {
                ReleaseSignatures.verifySignatureFile(data, doc, signers)
            } catch (e: ReleaseException) {
                if (e.code == ReleaseError.UNKNOWN_CODE) return true
            }
        }
        return false
    }

    /**
     * One check: fetch, verify (spec 8.3), and on success record the
     * anti-replay values and the update for the update screen.
     */
    suspend fun check(
        source: ReleaseSource,
        store: UpdateStateStore,
        installedVersionCode: Long,
        installedCert: String,
        nowMs: Long,
        signers: ReleaseSignerList = PinnedReleaseSigners.LIST,
    ): Result {
        val result = try {
            signers.checkPins()
            val files = UpdateFetcher.fetch(source, signers)
            try {
                val v = ReleaseVerifier.verifySignedFiles(
                    files, signers, nowMs / 1000, installedCert,
                    lastIssuedEpochSeconds = store.lastIssuedEpochSeconds,
                    highestSeen = store.highestSeen?.let { ReleaseVersion.parseOrNull(it) },
                    installedVersionCode = installedVersionCode,
                )
                UpdateStateRules.recordAccepted(store, v.notice)
                store.availableNotice = String(files.getValue(UpdateNotice.FILE_NAME), Charsets.UTF_8)
                store.availableMessage = String(files.getValue(ReleaseMessage.FILE_NAME), Charsets.UTF_8)
                Result(CheckOutcome.UPDATE_AVAILABLE, v)
            } catch (e: ReleaseException) {
                Result(outcomeFor(e.code, files, signers))
            }
        } catch (e: MirrorUnreachableException) {
            Result(CheckOutcome.MIRROR_UNREACHABLE)
        } catch (e: ReleaseException) {
            Result(CheckOutcome.SIGNATURE_FAILED)
        }
        if (result.outcome != CheckOutcome.UPDATE_AVAILABLE && result.outcome != CheckOutcome.MIRROR_UNREACHABLE) {
            store.availableNotice = null
            store.availableMessage = null
        }
        store.lastCheckedAtMs = nowMs
        store.lastOutcome = result.outcome.name
        return result
    }
}

/**
 * Resumable, capped download into app-private storage. A partial file is
 * continued with a Range request; anything past [expectedBytes] stops the
 * download and deletes the file.
 */
class ApkDownloader(private val client: OkHttpClient) {

    suspend fun download(url: String, target: File, expectedBytes: Long, onProgress: (Long) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            var have = if (target.exists()) target.length() else 0L
            if (have > expectedBytes) {
                target.delete()
                have = 0L
            }
            if (have == expectedBytes && have > 0) return@withContext target
            val builder = Request.Builder().url(url).header("User-Agent", UpdateHttp.USER_AGENT).get()
            if (have > 0) builder.header("Range", "bytes=$have-")
            client.newCall(builder.build()).execute().use { r ->
                val append = when {
                    have > 0 && r.code == 206 && r.header("Content-Range")?.startsWith("bytes $have-") == true -> true
                    r.code == 200 -> false
                    else -> {
                        if (r.code == 416) target.delete()
                        throw IOException("download failed")
                    }
                }
                var written = if (append) have else 0L
                val body = r.body ?: throw IOException("no body")
                FileOutputStream(target, append).use { out ->
                    val input = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > expectedBytes) {
                            out.close()
                            target.delete()
                            ReleaseError.APK_SIZE.fail("download is larger than APK bytes")
                        }
                        out.write(buf, 0, n)
                        onProgress(written)
                    }
                    out.fd.sync()
                }
                if (written != expectedBytes) throw IOException("download incomplete")
            }
            target
        }
}
