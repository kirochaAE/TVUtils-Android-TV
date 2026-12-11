package com.tvutils.mirrorreceiver;

import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.security.SecureRandom;
import java.util.Arrays;

/** One exclusive slot in this receiver process: idle -> prepared -> active, or idle -> manual. */
final class ReceiverInvites {
    private static final long PREPARE_MS = 15_000;
    private static final String HEX = "0123456789abcdef";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable EXPIRE = ReceiverInvites::expire;
    private static Pending pending;
    private static InviteServer active;

    private ReceiverInvites() {}

    private static final class Pending {
        final LanInterface lan;
        final long deadline;
        final byte[] key;

        Pending(LanInterface lan, byte[] key) {
            this.lan = lan;
            this.key = key;
            deadline = SystemClock.elapsedRealtime() + PREPARE_MS;
        }
    }

    static synchronized Bundle prepare(LanInterface lan) {
        expire();
        if (pending != null || active != null) return Bundle.EMPTY;
        byte[] key = new byte[InviteServer.KEY_BYTES];
        try {
            RANDOM.nextBytes(key);
            Pending grant = new Pending(lan, key);
            if (!MAIN.postDelayed(EXPIRE, PREPARE_MS)) return Bundle.EMPTY;
            Bundle result = new Bundle(1);
            result.putString("invite", bundleValue(lan.address.getHostAddress(), key));
            pending = grant;
            return result;
        } finally {
            if (pending == null) {
                Arrays.fill(key, (byte) 0);
                MAIN.removeCallbacks(EXPIRE);
            }
        }
    }

    // Only this one returned String must cross Binder. Do not make a separate hex String.
    private static String bundleValue(String address, byte[] key) {
        int pos = address.length();
        char[] value = new char[pos + 1 + key.length * 2];
        try {
            address.getChars(0, pos, value, 0);
            value[pos++] = ':';
            for (byte b : key) {
                value[pos++] = HEX.charAt((b >>> 4) & 15);
                value[pos++] = HEX.charAt(b & 15);
            }
            return new String(value);
        } finally {
            Arrays.fill(value, '\0');
        }
    }

    private static synchronized void expire() {
        if (pending != null && SystemClock.elapsedRealtime() >= pending.deadline) discardPending();
    }

    static synchronized void discardPending() {
        if (pending == null) return;
        Arrays.fill(pending.key, (byte) 0);
        pending = null;
        MAIN.removeCallbacks(EXPIRE);
    }

    static synchronized InviteServer takePrepared(ConnectivityManager cm, InviteServer.Events events) {
        expire();
        if (pending == null || active != null) return null;
        Pending grant = pending;
        MAIN.removeCallbacks(EXPIRE);
        pending = null;
        try {
            // Compare Network identity, address, prefix and transport. Recheck the absolute
            // deadline after the system-service calls as well (including time spent asleep).
            if (!grant.lan.isCurrent(cm) || SystemClock.elapsedRealtime() >= grant.deadline) return null;
            active = new InviteServer(grant.lan, events, grant.key);
            return active;
        } finally {
            if (active == null) Arrays.fill(grant.key, (byte) 0); // Otherwise the server owns it.
        }
    }

    static synchronized InviteServer createManual(LanInterface lan, InviteServer.Events events) {
        expire();
        if (pending != null || active != null) return null;
        active = new InviteServer(lan, events, null);
        return active;
    }

    static synchronized void release(InviteServer server) {
        if (active == server) active = null;
    }
}
