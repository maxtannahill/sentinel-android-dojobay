package com.samourai.sentinel.core.access;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.bouncycastle.util.encoders.Hex;
import org.jetbrains.annotations.NotNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.function.LongSupplier;

//import android.util.Log;

public class AccessFactory {

    public static final long TIMEOUT_DELAY = 1000L * 60 * 15;
    private static final long NEVER = Long.MIN_VALUE;
    /** #290: monotonic idle clock, immune to wall-clock changes. NEVER means no unlock yet. */
    private static long lastPin = NEVER;
    private static LongSupplier clock = SystemClock::elapsedRealtime;

    public static final int MIN_PIN_LENGTH = 5;
    public static final int MAX_PIN_LENGTH = 8;

    private static boolean isLoggedIn = false;
    private static String _pin = "";
    private static boolean isPinProtected = false;
    private static byte[] dataKey = null;

    private static AccessFactory instance = null;

    private AccessFactory() {
        ;
    }

    public static AccessFactory getInstance(Context ctx) {
        if (instance == null) {
            instance = new AccessFactory();
        }
        return instance;
    }

    public void setIsLoggedIn(boolean logged) {
        isLoggedIn = logged;
    }


    /**
     * Previous PIN verifier. New installs do not store one. Still used to
     * recognise a correct PIN while an older install is migrated.
     * #788: the digest is compared in constant time. A missing or
     * malformed verifier does not match.
     */
    public boolean validateHash(@NotNull String pin, @Nullable String pinHash) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] actual = digest.digest(pin.getBytes(StandardCharsets.UTF_8));
        byte[] expected = new byte[actual.length];
        boolean wellFormed = fillExpectedHash(pinHash, expected);
        // Always compare the full digest. Skipping this when the stored
        // value is malformed would make that case take a different time.
        boolean equal = MessageDigest.isEqual(actual, expected);
        Arrays.fill(actual, (byte) 0);
        Arrays.fill(expected, (byte) 0);
        return wellFormed && equal;
    }

    /** Copies a 32-byte hex digest into {@code expected}. Anything else leaves it zeroed. */
    private static boolean fillExpectedHash(String pinHash, byte[] expected) {
        if (pinHash == null || pinHash.length() != expected.length * 2) {
            return false;
        }
        try {
            byte[] parsed = Hex.decode(pinHash);
            try {
                if (parsed.length != expected.length) {
                    return false;
                }
                System.arraycopy(parsed, 0, expected, 0, expected.length);
                return true;
            } finally {
                Arrays.fill(parsed, (byte) 0);
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Unlocked payload key for this process. Null until a PIN is entered,
     * and null when payload files are stored without a PIN.
     */
    @Nullable
    public byte[] getDataKey() {
        return dataKey;
    }

    public void setDataKey(@Nullable byte[] key) {
        if (dataKey != null && dataKey != key) {
            Arrays.fill(dataKey, (byte) 0);
        }
        dataKey = key;
    }

    public void clearDataKey() {
        setDataKey(null);
    }

    public String getPin() {
        return _pin;
    }

    /**
     * Note: {@code pin} may be null, which clears the in-memory PIN. Callers
     * such as the "clear wallet" flow rely on this.
     */
    public void setPin(String pin) {
        _pin = pin;
        if (pin != null && !pin.isEmpty()) {
            isPinProtected = true;
        }
        updatePin();
    }

    /**
     * True once a PIN has been supplied for this process.
     *
     * Used to prevent writing a payload in plaintext after {@link #setPin(String)}
     * has been passed null, which would produce a file that can never be
     * decrypted on the next launch.
     */
    public boolean isPinProtected() {
        return isPinProtected;
    }

    public void setPinProtected(boolean protectedFlag) {
        isPinProtected = protectedFlag;
    }

    /**
     * #300: true only after this process has passed EntryActivity's
     * unlock (or the no-PIN path). A new process starts false, so an
     * activity Android restores before the PIN cannot read payloads.
     * Static on purpose: the Koin instance and getInstance() must agree,
     * and both already share the PIN fields this way.
     */
    private static boolean sessionAdmitted = false;

    public boolean isSessionAdmitted() {
        return sessionAdmitted;
    }

    public void admitSession() {
        sessionAdmitted = true;
    }


    public void updatePin() {
        lastPin = clock.getAsLong();
    }

    /**
     * #290: restarts the idle window for real user interaction, but
     * only while the session is still live. Once the window has run
     * out, the touch that finds it expired must not revive it: the lock
     * decides, not the interaction. Returns true when refreshed.
     */
    public boolean refreshIfActive() {
        if (isTimedOut()) {
            return false;
        }
        updatePin();
        return true;
    }

    public boolean isTimedOut() {
        return lastPin == NEVER || (clock.getAsLong() - lastPin) > TIMEOUT_DELAY;
    }

    public void reset() {
        lastPin = NEVER;
    }

    /** Test seam for the idle clock. Pass null to restore the system clock. */
    public static void setClockForTest(@Nullable LongSupplier testClock) {
        clock = testClock != null ? testClock : SystemClock::elapsedRealtime;
    }
}
