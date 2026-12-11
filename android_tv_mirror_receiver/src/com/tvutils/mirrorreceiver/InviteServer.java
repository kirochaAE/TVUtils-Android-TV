package com.tvutils.mirrorreceiver;

import android.os.SystemClock;

import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** One foreground invite, one authenticated SDP exchange, no HTTP or media over TCP. */
final class InviteServer implements Closeable {
    static final int PORT = 47937;
    static final int KEY_BYTES = 16;
    static final int INVITE_MS = 120_000;
    static final int ANSWER_MS = 15_000;
    private static final int READ_MS = 8_000;
    private static final int MAX_FAILURES = 8;
    private static final byte[] MAGIC = "TVWR1".getBytes(StandardCharsets.US_ASCII);

    interface Events {
        // Null for a prepared invitation: never turn a privileged grant into a visible QR.
        void listening(InviteServer server, InviteQr manualQr);
        void offer(InviteServer server, String sdp, String peerIp, CompletableFuture<String> answer);
        void answered(InviteServer server);
        void failed(InviteServer server, String reason);
    }

    final LanInterface lan;
    private final Events events;
    private final SecureRandom random = new SecureRandom();
    private final CompletableFuture<String> answer = new CompletableFuture<>();
    private volatile boolean closed;
    private boolean started;
    private byte[] preparedKey; // Owned here until the worker takes it. Null for manual invites.
    private InviteQr display; // Also invalidates artwork held by a queued UI callback.
    private ServerSocket listener;
    private Socket client;

    InviteServer(LanInterface lan, Events events, byte[] preparedKey) {
        this.lan = lan;
        this.events = events;
        this.preparedKey = preparedKey;
    }

    synchronized void start() {
        if (started || closed) throw new IllegalStateException("Invite is no longer available");
        started = true;
        try {
            new Thread(this::run, "TVUtils invite").start();
        } catch (RuntimeException | Error unavailable) {
            close();
            throw unavailable;
        }
    }

    @Override public synchronized void close() {
        closed = true;
        clearDisplay();
        if (preparedKey != null) {
            Arrays.fill(preparedKey, (byte) 0);
            preparedKey = null;
        }
        quietClose(listener);
        quietClose(client);
        answer.cancel(false);
    }

    private void run() {
        byte[] key;
        boolean manual;
        synchronized (this) {
            if (closed) return;
            manual = preparedKey == null;
            key = manual ? new byte[KEY_BYTES] : preparedKey;
            preparedKey = null; // From here the worker alone uses and wipes the key in finally.
        }
        boolean accepted = false;
        try (ServerSocket socket = new ServerSocket()) {
            synchronized (this) {
                if (closed) return;
                listener = socket;
            }
            // Never listen on a wildcard or publish the manual key before the socket is ready.
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(lan.address, PORT), 1);
            if (manual) random.nextBytes(key);
            long expires = SystemClock.elapsedRealtime() + INVITE_MS;
            InviteQr qr = manual ? InviteQr.encode(lan.address, key, expires) : null;
            synchronized (this) {
                if (closed) {
                    if (qr != null) qr.clear();
                    return;
                }
                display = qr;
            }
            events.listening(this, qr);
            for (int failures = 0; !closed && failures < MAX_FAILURES; failures++) {
                socket.setSoTimeout(remaining(expires));
                try (Socket peer = socket.accept()) {
                    synchronized (this) {
                        if (closed) return;
                        client = peer;
                    }
                    if (!lan.admits(peer.getInetAddress()) || !lan.address.equals(peer.getLocalAddress())) continue;
                    String peerIp = peer.getInetAddress().getHostAddress();
                    byte[] challenge = new byte[16];
                    random.nextBytes(challenge);
                    DataOutputStream out;
                    byte[] offerNonce;
                    byte[] plainOffer;
                    boolean appAudio = false;
                    try {
                        out = new DataOutputStream(peer.getOutputStream());
                        out.write(MAGIC);
                        out.write(challenge);
                        out.flush();
                        long readDeadline = Math.min(expires, SystemClock.elapsedRealtime() + READ_MS);
                        byte[] length = new byte[4];
                        readFully(peer, length, readDeadline);
                        int size = ByteBuffer.wrap(length).getInt();
                        if (size < 29 || size > MirrorSdp.MAX_BYTES + 28) continue;
                        byte[] record = new byte[size];
                        readFully(peer, record, readDeadline);
                        offerNonce = Arrays.copyOf(record, 12);
                        Cipher video = gcm(Cipher.DECRYPT_MODE, key, offerNonce, "offer", challenge, false);
                        try {
                            plainOffer = video.doFinal(record, 12, size - 12);
                        } catch (AEADBadTagException notVideo) {
                            // Only a tag mismatch permits checking the other context on this exact record.
                            plainOffer = gcm(Cipher.DECRYPT_MODE, key, offerNonce, "offer", challenge, true)
                                    .doFinal(record, 12, size - 12);
                            appAudio = true;
                        }
                    } catch (IOException | BadPaddingException invalidAttempt) {
                        continue;
                    }
                    // Authentication consumes the invite. Invalid SDP cannot trigger another mode or peer.
                    accepted = true;
                    String offer;
                    try {
                        if (closed) return;
                        clearDisplay();
                        socket.close();
                        String sdp = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plainOffer)).toString();
                        offer = MirrorSdp.offer(sdp, peerIp, appAudio);
                        remaining(expires);
                    } finally {
                        Arrays.fill(plainOffer, (byte) 0);
                    }
                    if (closed) return;
                    events.offer(this, offer, peerIp, answer);
                    String localSdp = answer.get(ANSWER_MS, TimeUnit.MILLISECONDS);
                    byte[] plain = MirrorSdp.answer(localSdp, lan.address.getHostAddress(), appAudio)
                            .getBytes(StandardCharsets.UTF_8);
                    try {
                        if (closed || plain.length == 0 || plain.length > MirrorSdp.MAX_BYTES) return;
                        byte[] nonce = new byte[12];
                        do {
                            random.nextBytes(nonce);
                        } while (Arrays.equals(nonce, offerNonce));
                        byte[] encrypted = gcm(Cipher.ENCRYPT_MODE, key, nonce, "answer", challenge, appAudio)
                                .doFinal(plain);
                        Arrays.fill(key, (byte) 0); // Do not retain the key during socket writes.
                        out.writeInt(nonce.length + encrypted.length);
                        out.write(nonce);
                        out.write(encrypted);
                        out.flush();
                    } finally {
                        Arrays.fill(plain, (byte) 0);
                    }
                    events.answered(this);
                    return;
                } finally {
                    synchronized (this) {
                        client = null;
                    }
                }
            }
            fail("Too many unsuccessful connections. Create a new invite.");
        } catch (SocketTimeoutException expired) {
            fail("Invite expired. Create a new one when you’re ready.");
        } catch (Exception unavailable) {
            fail(accepted ? "Could not negotiate the requested mirroring session. Create a new invite."
                    : "Could not listen on this LAN. Check the TV’s network and try again.");
        } finally {
            clearDisplay();
            Arrays.fill(key, (byte) 0);
            synchronized (this) {
                listener = null;
            }
        }
    }

    private static Cipher gcm(int mode, byte[] key, byte[] nonce, String role, byte[] challenge, boolean appAudio)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(((appAudio ? "TVWR2 " : "TVWR1 ") + role).getBytes(StandardCharsets.US_ASCII));
        cipher.updateAAD(challenge);
        return cipher;
    }

    private static int remaining(long until) throws SocketTimeoutException {
        long ms = until - SystemClock.elapsedRealtime();
        if (ms <= 0) throw new SocketTimeoutException();
        return (int) ms;
    }

    private static void readFully(Socket socket, byte[] dest, long until) throws IOException {
        InputStream in = socket.getInputStream();
        int offset = 0;
        while (offset < dest.length) {
            socket.setSoTimeout(remaining(until));
            int count = in.read(dest, offset, dest.length - offset);
            if (count <= 0) throw new EOFException();
            offset += count;
        }
        remaining(until); // A drip-fed record cannot outlive the original absolute deadline.
    }

    private void fail(String reason) {
        clearDisplay();
        if (!closed) events.failed(this, reason);
    }

    private synchronized void clearDisplay() {
        if (display != null) {
            display.clear();
            display = null;
        }
    }

    private static void quietClose(Closeable socket) {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
            // Closing is idempotent, including a socket the worker has already released.
        }
    }
}
