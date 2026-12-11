package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadChangedException
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.isLegacyOpenSslPayload
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.crypto.AESUtil
import com.samourai.wallet.crypto.AesGcm
import com.samourai.wallet.crypto.Argon2Kdf
import com.samourai.wallet.crypto.AuthTagException
import com.samourai.wallet.util.CharSequenceX
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import timber.log.Timber
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * PIN material for the payload key.
 *
 * The data key is random. It is wrapped with AES-GCM under a key from
 * Argon2id(PIN, salt). When the device keystore is usable, that wrap is
 * sealed again before it is stored. Unlock succeeds only when both layers
 * that were written open. A previous install that still has [pinHash] is
 * rewritten on the next successful unlock; the verifier is removed only
 * after the payload files are in the current format.
 *
 * #790: when the keystore cannot seal, the wrap is stored with
 * `"sealed": false`. That field is written in the same preference write
 * as the wrap, so it cannot fall out of step with it; it is the durable
 * record of the fallback ([PinMaterialStore.isWrapUnsealed]) that the app
 * warns about. The next successful unlock with a working keystore seals
 * the same wrap. A wrap that is already sealed is never rewritten
 * unsealed.
 *
 * Once a wrap has been sealed, [SealMarker] records that in the keystore,
 * and an unsealed wrap is refused from then on (a copy of an earlier
 * unsealed wrap written back). A PIN removal or a new first PIN clears it.
 */
class PinVault(
    private val store: PinMaterialStore,
    private val access: AccessFactory = AccessFactory.getInstance(null),
    private val sealer: AtRestSealer = AtRestSealers.deviceDefault(),
    private val marker: SealMarker = KeystoreSealMarker()
) {

    constructor(prefs: PrefsUtil) : this(PrefsPinMaterialStore(prefs))

    fun enable(pin: String) {
        val current = access.dataKey
        if (current != null && current.isNotEmpty()) {
            // Already unlocked. Wrap this key again instead of minting a
            // second one, which would leave existing payload files unreadable.
            // #790: a sealed wrap is not replaced by an unsealed one.
            store.pinKeyMaterial = wrapDek(pin, current, allowUnsealed = !store.isWrapSealed())
            markIfSealed()
            store.pinEnabled = true
            access.pin = pin
            access.setPinProtected(true)
            access.setIsLoggedIn(true)
            return
        }
        val existing = store.pinKeyMaterial
        if (!existing.isNullOrBlank()) {
            install(pin, openDek(pin, existing))
            resealIfUnsealed(existing)
            markIfSealed()
            store.pinEnabled = true
            return
        }
        // #790: no PIN data, yet current-format payloads exist. A new data
        // key would leave them unreadable, so refuse (see [unlock]).
        if (store.hasModernPayloads()) {
            throw PinDataMissingException()
        }
        // A previous verifier means payload files may still be in the
        // previous format. Refuse a different PIN so those files stay readable.
        if (!store.pinHash.isNullOrBlank() && !legacyMatches(pin)) {
            throw WrongPinException()
        }
        val dek = ByteArray(AesGcm.KEY_LEN)
        random.nextBytes(dek)
        try {
            store.pinKeyMaterial = wrapDek(pin, dek)
        } catch (e: Exception) {
            dek.fill(0)
            throw e
        }
        // A first PIN: any marker left from an earlier PIN does not apply.
        markFreshWrap()
        store.pinEnabled = true
        access.dataKey = dek
        access.pin = pin
        access.setPinProtected(true)
        access.setIsLoggedIn(true)
    }

    /**
     * Install a key from [pin] only when this device has none yet.
     * Used after a backup PIN has already been accepted, so a fresh
     * restore writes payloads under the current format. When a key is
     * already unlocked, [records] that are still plaintext are rewritten.
     */
    fun protectFreshImport(pin: String, records: List<PayloadRecord> = emptyList()) {
        if (access.dataKey == null && !store.isPinConfigured()) {
            enable(pin)
        }
        if (access.dataKey != null) {
            upgradeExisting(records)
        }
    }

    /**
     * Checks [pin] against the configured verifier without mutating [AccessFactory],
     * [PinMaterialStore], or any payload files. Used by in-session gates (Export / Erase)
     * that only need to verify the current PIN.
     */
    fun verify(pin: String): UnlockResult {
        if (!store.isPinConfigured()) {
            return if (store.hasEncryptedPayloads()) pinDataMissing() else UnlockResult.NotConfigured
        }
        val material = store.pinKeyMaterial
        if (!material.isNullOrBlank()) {
            val dek = try {
                openDek(pin, material)
            } catch (e: WrongPinException) {
                return UnlockResult.WrongPin
            } catch (e: SealKeyLostException) {
                return keyLost()
            } catch (e: SealDamagedException) {
                return damaged()
            } catch (e: SealRemovedException) {
                return sealRemoved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "PIN material could not be opened")
                return UnlockResult.Unavailable(UNAVAILABLE)
            }
            dek.fill(0)
            return UnlockResult.Success
        }
        // #790: a legacy verifier with no PIN data and current-format
        // payloads is not a previous install, see [unlock].
        if (store.hasModernPayloads()) {
            return pinDataMissing()
        }
        return if (legacyMatches(pin)) UnlockResult.Success else UnlockResult.WrongPin
    }

    fun unlock(pin: String, records: List<PayloadRecord> = emptyList()): UnlockResult {
        if (!store.isPinConfigured()) {
            return if (store.hasEncryptedPayloads() || encryptedPayloadOnDisk(records)) {
                pinDataMissing()
            } else {
                UnlockResult.NotConfigured
            }
        }
        val material = store.pinKeyMaterial
        if (!material.isNullOrBlank()) {
            val dek = try {
                openDek(pin, material)
            } catch (e: WrongPinException) {
                return UnlockResult.WrongPin
            } catch (e: SealKeyLostException) {
                return keyLost()
            } catch (e: SealDamagedException) {
                return damaged()
            } catch (e: SealRemovedException) {
                return sealRemoved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Unlock material could not be opened")
                return UnlockResult.Unavailable(UNAVAILABLE)
            }
            install(pin, dek)
            resealIfUnsealed(material)
            markIfSealed()
            // Also covers a PIN that was saved and then the process stopped
            // before payload files were rewritten, including a removal that
            // wrote plaintext and did not finish clearing the wrap.
            if (upgradeExisting(records)) {
                markPayloadsCurrent()
            }
            return UnlockResult.Success
        }
        // #790: the PIN data is blank and only a legacy verifier is left. A
        // previous install has previous-format payloads and migrates here.
        // Current-format payloads cannot exist without the PIN data that
        // opens them, so this is lost or removed PIN data. Migrating would
        // mint a new data key over files the real one still protects.
        if (store.hasModernPayloads() || modernPayloadOnDisk(records)) {
            return pinDataMissing()
        }
        if (!legacyMatches(pin)) {
            return UnlockResult.WrongPin
        }
        access.pin = pin
        access.setPinProtected(true)
        access.setIsLoggedIn(true)
        val dek = ByteArray(AesGcm.KEY_LEN)
        random.nextBytes(dek)
        try {
            store.pinKeyMaterial = wrapDek(pin, dek)
            store.pinEnabled = true
            access.dataKey = dek
            markFreshWrap()
        } catch (e: Exception) {
            access.pin = null
            access.setPinProtected(false)
            Timber.w(e, "Could not install a data key")
            return UnlockResult.Unavailable(UNAVAILABLE)
        }
        if (upgradeExisting(records)) {
            markPayloadsCurrent()
        }
        return UnlockResult.Success
    }

    /** Drops the previous verifier once payload files are in the current format. */
    fun markPayloadsCurrent() {
        if (!store.pinHash.isNullOrBlank()) {
            store.pinHash = ""
        }
    }

    /**
     * Rewrite payload files that are still plaintext or in the previous
     * format. Returns false when a previous-format file could not be read
     * or rewritten, leaving it in place.
     *
     * #786: the rewrite never keeps the replaced file as `.bak`
     * ([PayloadRecord.rewriteProtected]), and for a payload that is already
     * current, a plaintext or previous-format `.bak` left by an earlier
     * version is removed once the live file has opened
     * ([PayloadRecord.dropUnprotectedLeftovers]). That cleanup does not
     * change the return value: a leftover that could not be removed is
     * logged and tried again on the next unlock.
     */
    fun upgradeExisting(records: List<PayloadRecord>): Boolean {
        var complete = true
        for (record in records) {
            // #786: the rewrite only replaces the bytes it was derived from.
            // If a newer write landed in between, read again once.
            var outcome = upgradeOne(record)
            if (outcome == Upgrade.CHANGED) {
                outcome = upgradeOne(record)
            }
            if (outcome != Upgrade.DONE) {
                complete = false
            }
        }
        return complete
    }

    private enum class Upgrade { DONE, FAILED, CHANGED }

    private fun upgradeOne(record: PayloadRecord): Upgrade {
        val raw = try {
            record.readRaw() ?: return Upgrade.DONE
        } catch (e: Exception) {
            Timber.w(e, "Could not read %s", record.name)
            return Upgrade.FAILED
        }
        if (PayloadCipher.isModern(raw)) {
            try {
                record.decrypt(raw)
            } catch (e: Exception) {
                Timber.w(e, "Current payload %s did not open", record.name)
                return Upgrade.FAILED
            }
            // Existing installs get the protection marker here, from the
            // payload that just opened with the data key.
            record.markProtectedQuietly()
            if (!record.dropUnprotectedLeftovers()) {
                Timber.w("Leftover copy of %s not removed yet", record.name)
            }
            return Upgrade.DONE
        }
        val plain = try {
            if (isLegacyOpenSslPayload(raw)) record.decrypt(raw) else raw
        } catch (e: Exception) {
            Timber.w(e, "Previous payload %s left unchanged", record.name)
            return Upgrade.FAILED
        }
        return try {
            // Verifies the replacement before the old bytes go, and
            // drops the old .bak only after that (keepBackup=false).
            record.rewriteProtected(raw, plain)
            Upgrade.DONE
        } catch (e: PayloadChangedException) {
            Timber.w("%s changed while it was being rewritten", record.name)
            Upgrade.CHANGED
        } catch (e: Exception) {
            Timber.w(e, "Could not rewrite %s", record.name)
            Upgrade.FAILED
        }
    }

    /**
     * Writes [plain] back for one payload. If the payload changed since it
     * was read, reads it again once (with the kept key, since the session
     * key is already cleared) and tries again; a second change fails the
     * removal, which restores protection.
     */
    private fun removeProtection(
        record: PayloadRecord,
        raw: String,
        plain: String,
        key: ByteArray?,
        pin: String?,
    ) {
        try {
            record.writeForPinRemoval(raw, plain)
        } catch (e: PayloadChangedException) {
            val again = record.readRaw() ?: return
            record.writeForPinRemoval(again, plainOf(again, key, pin))
        }
    }

    private fun plainOf(raw: String, key: ByteArray?, pin: String?): String = when {
        PayloadCipher.isModern(raw) -> PayloadCipher.decrypt(
            raw,
            key ?: throw IllegalStateException("No data key to read the payload"),
        )
        isLegacyOpenSslPayload(raw) -> AESUtil.decryptSHA256(
            raw,
            CharSequenceX(pin ?: throw IllegalStateException("No PIN to read the payload")),
            AESUtil.DefaultPBKDF2HMACSHA256Iterations,
        )
        else -> raw
    }

    fun disable(pin: String, records: List<PayloadRecord>): Boolean {
        if (unlock(pin, records) != UnlockResult.Success) {
            return false
        }
        // #786: each payload is read under its file lock together with the
        // exact bytes it came from, so a write that lands before the
        // plaintext goes back is noticed instead of overwritten.
        val reads = ArrayList<Pair<PayloadRecord, Pair<String, String>>>()
        for (record in records) {
            val raw = record.readRaw() ?: continue
            reads.add(record to (raw to plainOf(raw, access.dataKey, access.pin)))
        }
        val keep = access.dataKey?.copyOf()
        val savedPin = access.pin
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        return try {
            // The marker goes first: a stop partway leaves PIN data in
            // place, and the next unlock marks the payloads again.
            for (record in records) {
                if (!record.clearProtectionMarker()) {
                    throw IllegalStateException("Could not clear the protection marker")
                }
            }
            for ((record, read) in reads) {
                removeProtection(record, read.first, read.second, keep, savedPin)
            }
            store.pinHash = ""
            store.pinKeyMaterial = ""
            store.pinEnabled = false
            marker.clear()
            access.setIsLoggedIn(false)
            keep?.fill(0)
            true
        } catch (e: Exception) {
            Timber.w(e, "Could not remove PIN protection")
            access.dataKey = keep
            access.pin = savedPin
            access.setPinProtected(savedPin?.isNotEmpty() == true)
            upgradeExisting(records)
            false
        }
    }

    /**
     * #790: a stored wrap that is sealed sets the marker. Also run after
     * unlocking a sealed wrap, which repairs a marker lost to a process
     * death between storing the wrap and setting it.
     */
    private fun markIfSealed() {
        if (store.isWrapSealed()) {
            marker.set()
        }
    }

    /** #790: a wrap for a first PIN replaces whatever was stored before. */
    private fun markFreshWrap() {
        if (store.isWrapSealed()) marker.set() else marker.clear()
    }

    /**
     * #790 tripwire: payloads on disk are encrypted but the PIN data is
     * gone from the preferences. Not "no PIN": unlock and the in-session
     * gates refuse, and this process will not write payloads in plaintext.
     */
    private fun pinDataMissing(): UnlockResult {
        access.setPinProtected(true)
        Timber.w("PIN data missing while payloads are encrypted")
        return UnlockResult.Unavailable(PIN_DATA_MISSING, UnavailableReason.PIN_DATA_MISSING)
    }

    private fun keyLost(): UnlockResult {
        Timber.w("Keystore key for the PIN wrap is gone")
        return UnlockResult.Unavailable(SEAL_KEY_LOST, UnavailableReason.SEAL_KEY_LOST)
    }

    private fun damaged(): UnlockResult {
        Timber.w("Sealed PIN wrap did not verify under the keystore key")
        return UnlockResult.Unavailable(SEAL_DAMAGED, UnavailableReason.SEAL_DAMAGED)
    }

    private fun sealRemoved(): UnlockResult {
        Timber.w("Unsealed PIN wrap refused after a seal was recorded")
        return UnlockResult.Unavailable(SEAL_REMOVED, UnavailableReason.SEAL_REMOVED)
    }

    private fun install(pin: String, dek: ByteArray) {
        access.dataKey = dek
        access.pin = pin
        access.setPinProtected(true)
        access.setIsLoggedIn(true)
    }

    private fun legacyMatches(pin: String): Boolean {
        val hash = store.pinHash
        if (hash.isNullOrBlank()) {
            return false
        }
        return try {
            access.validateHash(pin, hash)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * #790: seals an unsealed wrap once the keystore works again, after
     * [material] has just opened with the PIN. Only the outer layer
     * changes: salt, KDF parameters and the inner wrap stay as they are,
     * so no second key derivation runs and the format is unchanged. The
     * new value is written only after it has been opened again. Any
     * failure leaves the unsealed wrap (still flagged) for the next unlock.
     */
    private fun resealIfUnsealed(material: String) {
        if (!sealer.seals) {
            return
        }
        try {
            val json = SafeJson.parseObject(material, JsonSource.LOCAL)
            if (json.optBoolean("sealed", false)) {
                return
            }
            val inner = decode(json.optString("wrap"))
            val sealed = sealer.seal(inner)
            check(sealer.open(sealed).contentEquals(inner)) { "seal did not round-trip" }
            json.put("sealed", true)
            json.put("wrap", Base64.toBase64String(sealed))
            store.pinKeyMaterial = json.toString()
            Timber.i("PIN wrap is now sealed by the device keystore")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("PIN wrap still unsealed: %s", e.javaClass.simpleName)
        } catch (e: LinkageError) {
            Timber.w("PIN wrap still unsealed: %s", e.javaClass.simpleName)
        } catch (e: AssertionError) {
            Timber.w("PIN wrap still unsealed: %s", e.javaClass.simpleName)
        }
    }

    /**
     * Outer keystore seal for [inner], or null when it cannot be applied.
     * A null result is stored as `"sealed": false`, never silently.
     */
    private fun trySeal(inner: ByteArray): ByteArray? {
        if (!sealer.seals) {
            val reason = (sealer as? UnavailableAtRestSealer)?.reason ?: "no seal"
            Timber.w("PIN wrap stored without the keystore seal: %s", reason)
            return null
        }
        return try {
            val stored = sealer.seal(inner)
            check(sealer.open(stored).contentEquals(inner)) { "seal did not round-trip" }
            stored
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("PIN wrap stored without the keystore seal: %s", e.javaClass.simpleName)
            null
        } catch (e: LinkageError) {
            // A broken vendor provider can fail after the probe passed.
            Timber.w("PIN wrap stored without the keystore seal: %s", e.javaClass.simpleName)
            null
        } catch (e: AssertionError) {
            Timber.w("PIN wrap stored without the keystore seal: %s", e.javaClass.simpleName)
            null
        }
    }

    private fun wrapDek(pin: String, dek: ByteArray, allowUnsealed: Boolean = true): String {
        val salt = ByteArray(SALT_LEN)
        random.nextBytes(salt)
        val pinChars = pin.toCharArray()
        val kek = Argon2Kdf.derive(
            pinChars,
            salt,
            Argon2Kdf.PIN_MEMORY_KIB,
            Argon2Kdf.PIN_ITERATIONS,
            Argon2Kdf.PIN_PARALLELISM,
            AesGcm.KEY_LEN
        )
        try {
            val inner = AesGcm.encrypt(kek, dek)
            val sealedWrap = trySeal(inner)
            if (sealedWrap == null && !allowUnsealed) {
                // #790: keep the sealed wrap already stored.
                throw SealUnavailableException()
            }
            val sealed = sealedWrap != null
            val stored = sealedWrap ?: inner
            val back = AesGcm.decrypt(kek, inner)
            check(back.contentEquals(dek)) { "wrap did not round-trip" }
            back.fill(0)
            return JSONObject()
                .put("v", 1)
                .put("kdf", "argon2id")
                .put("salt", Base64.toBase64String(salt))
                .put("memoryKiB", Argon2Kdf.PIN_MEMORY_KIB)
                .put("iterations", Argon2Kdf.PIN_ITERATIONS)
                .put("parallelism", Argon2Kdf.PIN_PARALLELISM)
                .put("sealed", sealed)
                .put("wrap", Base64.toBase64String(stored))
                .toString()
        } finally {
            pinChars.fill('\u0000')
            kek.fill(0)
        }
    }

    private fun openDek(pin: String, material: String): ByteArray {
        val json = try {
            // #555: stored material is untrusted input; SafeJson caps
            // depth and value count before org.json runs.
            SafeJson.parseObject(material, JsonSource.LOCAL)
        } catch (e: Exception) {
            throw SealUnavailableException(e)
        }
        val memoryKiB = json.optInt("memoryKiB", -1)
        val iterations = json.optInt("iterations", -1)
        val parallelism = json.optInt("parallelism", -1)
        if (json.optString("kdf") != "argon2id" ||
            memoryKiB < 8 * 1024 || memoryKiB > 256 * 1024 ||
            iterations < 1 || iterations > 8 ||
            parallelism != 1
        ) {
            throw SealUnavailableException()
        }
        val salt = decode(json.optString("salt"))
        if (salt.size < 16 || salt.size > 64) {
            throw SealUnavailableException()
        }
        val wrap = decode(json.optString("wrap"))
        val inner = if (json.optBoolean("sealed", false)) {
            if (!sealer.seals) {
                throw SealUnavailableException()
            }
            try {
                sealer.open(wrap)
            } catch (e: SealKeyLostException) {
                throw e
            } catch (e: SealDamagedException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw SealUnavailableException(e)
            } catch (e: LinkageError) {
                throw SealUnavailableException(e)
            } catch (e: AssertionError) {
                throw SealUnavailableException(e)
            }
        } else {
            // #790: an unsealed wrap after a seal was recorded is a copy
            // of an earlier wrap written back. Refused, and not resealed.
            if (sealMarkerIsSet()) {
                throw SealRemovedException()
            }
            wrap
        }
        val pinChars = pin.toCharArray()
        val kek = Argon2Kdf.derive(
            pinChars,
            salt,
            memoryKiB,
            iterations,
            parallelism,
            AesGcm.KEY_LEN
        )
        try {
            return AesGcm.decrypt(kek, inner)
        } catch (e: AuthTagException) {
            throw WrongPinException()
        } finally {
            pinChars.fill('\u0000')
            kek.fill(0)
        }
    }

    /**
     * The marker, read for an unsealed wrap. A marker that cannot be read
     * is not taken as "not set": while this process's keystore works, the
     * unlock is refused as unavailable (the next attempt can read it).
     * When the keystore is down altogether ([AtRestSealer.seals] false,
     * so no seal can be checked or made), an unreadable marker is the same
     * outage and the unsealed wrap opens as before, with the warning.
     */
    private fun sealMarkerIsSet(): Boolean {
        return try {
            marker.isSet()
        } catch (e: SealUnavailableException) {
            if (sealer.seals) throw e
            false
        }
    }

    private fun decode(value: String): ByteArray {
        if (value.isEmpty()) {
            throw SealUnavailableException()
        }
        return try {
            Base64.decode(value)
        } catch (e: Exception) {
            throw SealUnavailableException(e)
        }
    }

    companion object {
        private const val SALT_LEN = 16
        private const val UNAVAILABLE = "Could not open saved unlock data. Try again."
        internal const val SEAL_KEY_LOST =
            "Device keystore lost the key for your saved PIN data. Restore from a backup."
        internal const val SEAL_DAMAGED =
            "Saved PIN data could not be verified with this device's keystore key. " +
                "The key or the saved data may be damaged. " +
                "If this keeps happening after a restart, restore from a backup."
        internal const val SEAL_REMOVED =
            "Saved PIN data lost its device keystore seal and will not be opened. Restore from a backup."
        internal const val PIN_DATA_MISSING =
            "Saved PIN data is missing from app settings, but wallet data is encrypted. Restore from a backup."
        private val random = SecureRandom()
    }
}

interface PinMaterialStore {
    var pinHash: String?
    var pinEnabled: Boolean?
    var pinKeyMaterial: String?

    fun isPinConfigured(): Boolean {
        return !pinKeyMaterial.isNullOrBlank() || !pinHash.isNullOrBlank()
    }

    /** #790 tripwire input: payload files on disk are stored encrypted. */
    fun hasEncryptedPayloads(): Boolean = false

    /** #790: payload files on disk are in the current encrypted format. */
    fun hasModernPayloads(): Boolean = false

    /**
     * #790: true when a PIN wrap is stored without the keystore seal.
     * Read from the wrap's own `"sealed"` field, so it is durable across
     * process death and always matches what is stored.
     */
    fun isWrapUnsealed(): Boolean = sealedField() == false

    /** True when a PIN wrap is stored and sealed. */
    fun isWrapSealed(): Boolean = sealedField() == true

    private fun sealedField(): Boolean? {
        val material = pinKeyMaterial
        if (material.isNullOrBlank()) {
            return null
        }
        return try {
            SafeJson.parseObject(material, JsonSource.LOCAL).optBoolean("sealed", false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}

class PrefsPinMaterialStore(private val prefs: PrefsUtil) : PinMaterialStore {
    override var pinHash: String?
        get() = prefs.pinHash
        set(value) {
            prefs.pinHash = value ?: ""
        }
    override var pinEnabled: Boolean?
        get() = prefs.pinEnabled
        set(value) {
            prefs.pinEnabled = value ?: false
        }
    override var pinKeyMaterial: String?
        get() = prefs.pinKeyMaterial
        set(value) {
            prefs.pinKeyMaterial = value ?: ""
        }

    override fun hasEncryptedPayloads(): Boolean = prefs.hasEncryptedPayloads()

    override fun hasModernPayloads(): Boolean = prefs.hasModernPayloads()
}

class MemoryPinMaterialStore : PinMaterialStore {
    override var pinHash: String? = ""
    override var pinEnabled: Boolean? = false
    override var pinKeyMaterial: String? = ""
    var payloads: List<PayloadRecord> = emptyList()
    override fun hasEncryptedPayloads(): Boolean = encryptedPayloadOnDisk(payloads)
    override fun hasModernPayloads(): Boolean = modernPayloadOnDisk(payloads)
}

sealed class UnlockResult {
    object Success : UnlockResult()
    object WrongPin : UnlockResult()
    object NotConfigured : UnlockResult()
    data class Unavailable(
        val message: String,
        val reason: UnavailableReason = UnavailableReason.TRY_AGAIN,
    ) : UnlockResult()
}

/** Why the PIN could not be checked. Only [TRY_AGAIN] can pass by itself. */
enum class UnavailableReason {
    /** A keystore or storage call failed; the next attempt may work. */
    TRY_AGAIN,
    /** The keystore key that sealed the PIN data is gone. */
    SEAL_KEY_LOST,
    /** The sealed PIN data no longer verifies under the keystore key. */
    SEAL_DAMAGED,
    /** An unsealed wrap after a seal was recorded (written back). */
    SEAL_REMOVED,
    /** Encrypted payloads on disk, but no PIN data in the preferences. */
    PIN_DATA_MISSING,
}

private class WrongPinException : Exception()

private class SealRemovedException : Exception()

private class PinDataMissingException : Exception()
