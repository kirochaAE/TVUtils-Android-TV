package com.tvutils.mirrorreceiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.net.Inet4Address;
import java.util.Arrays;
import java.util.EnumMap;

/** Ephemeral manual-invite artwork, shared by the owning invite worker and the foreground view. */
final class InviteQr {
    private static final String PREFIX = "tvutils-mirror:v1:";
    private static final String HEX = "0123456789abcdef";
    private final long deadline;
    private BitMatrix modules;

    private InviteQr(BitMatrix modules, long deadline) {
        this.modules = modules;
        this.deadline = deadline;
    }

    static InviteQr encode(Inet4Address lanAddress, byte[] key, long deadline) throws WriterException {
        // The socket has already bound this numeric, RFC1918 LanInterface address. No URL or port.
        String ip = lanAddress.getHostAddress();
        char[] payload = new char[PREFIX.length() + ip.length() + 1 + key.length * 2];
        try {
            PREFIX.getChars(0, PREFIX.length(), payload, 0);
            ip.getChars(0, ip.length(), payload, PREFIX.length());
            int pos = PREFIX.length() + ip.length();
            payload[pos++] = ':';
            for (byte b : key) {
                payload[pos++] = HEX.charAt((b >>> 4) & 15);
                payload[pos++] = HEX.charAt(b & 15);
            }
            EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 4); // Four white modules on each edge, inside the matrix.
            // ZXing requires a String. Never retain it, make a separate key String or pass it to UI.
            BitMatrix modules = new QRCodeWriter().encode(new String(payload), BarcodeFormat.QR_CODE, 0, 0, hints);
            return new InviteQr(modules, deadline);
        } finally {
            Arrays.fill(payload, '\0');
        }
    }

    synchronized boolean available() {
        if (SystemClock.elapsedRealtime() >= deadline) clear();
        return modules != null;
    }

    synchronized void clear() {
        if (modules != null) {
            modules.clear();
            modules = null;
        }
    }

    private synchronized void draw(Canvas canvas, int width, int height, Paint paint) {
        if (!available()) return;
        int size = modules.getWidth();
        int scale = Math.min(width, height) / size;
        if (scale < 1) return;
        int side = size * scale;
        int left = (width - side) / 2;
        int top = (height - side) / 2;
        paint.setColor(Color.WHITE);
        canvas.drawRect(left, top, left + side, top + side, paint);
        paint.setColor(Color.BLACK);
        for (int y = 0; y < size; y++) {
            int x = 0;
            while (x < size) {
                while (x < size && !modules.get(x, y)) x++;
                int start = x;
                while (x < size && modules.get(x, y)) x++;
                if (x > start) {
                    canvas.drawRect(left + start * scale, top + y * scale,
                            left + x * scale, top + (y + 1) * scale, paint);
                }
            }
        }
    }

    /** No bitmap, interpolated image, selectable text, focus target or saved view state. */
    static final class Display extends View {
        private final Paint paint = new Paint(0);
        private InviteQr code;

        Display(Context context) {
            super(context);
            setFocusable(false);
            setSaveEnabled(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setImportantForContentCapture(IMPORTANT_FOR_CONTENT_CAPTURE_NO);
            setVisibility(GONE);
        }

        void show(InviteQr code) {
            this.code = code;
            setVisibility(VISIBLE);
            invalidate();
        }

        void hide() {
            if (code != null) code.clear();
            code = null;
            setVisibility(GONE);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (code != null) code.draw(canvas, getWidth(), getHeight(), paint);
        }
    }
}
