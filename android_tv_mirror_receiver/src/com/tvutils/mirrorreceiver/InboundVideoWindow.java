package com.tvutils.mirrorreceiver;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import org.webrtc.PeerConnection;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsReport;
import org.webrtc.RtpReceiver;

import java.util.Map;

/** Local TV developer diagnostic, opt-in via the DEBUG log tag; never part of the invite or SDP. */
final class InboundVideoWindow {
    private static final String TAG = "TVUtilsMirror";
    private static final long WINDOW_MS = 5_000;
    private static final long UNKNOWN = -1;
    private final Handler main;
    private final VideoOutput.Swaps swaps;
    private final Runnable sample = this::request;
    private PeerConnection pc;
    private RtpReceiver receiver;
    private Sample previous;

    InboundVideoWindow(Handler main, VideoOutput.Swaps swaps) {
        this.main = main;
        this.swaps = swaps;
    }

    void start(PeerConnection pc, RtpReceiver receiver) {
        if (!Log.isLoggable(TAG, Log.DEBUG)) return;
        this.pc = pc;
        this.receiver = receiver;
        request(); // Baseline, not a since-session-start delta.
    }

    private void request() {
        if (pc == null || !Log.isLoggable(TAG, Log.DEBUG)) {
            close();
            return;
        }
        try {
            pc.getStats(receiver, this::onStats);
        } catch (RuntimeException | LinkageError unavailable) {
            close(); // A missing stats API must not tear down the media session.
        }
    }

    private void onStats(RTCStatsReport report) {
        try {
            // Do not queue the report (it can contain endpoints); keep only the video counters.
            Sample current = new Sample(report, SystemClock.elapsedRealtime(), swaps.count());
            main.post(() -> received(current));
        } catch (RuntimeException | LinkageError unavailable) {
            main.post(this::close);
        }
    }

    private void received(Sample current) {
        if (pc == null || !Log.isLoggable(TAG, Log.DEBUG)) {
            close();
            return; // Includes a callback already in flight when Stop disposed the peer.
        }
        if (previous != null && current.ms > previous.ms) {
            boolean sameStream = current.stream != null && current.stream.equals(previous.stream);
            Log.d(TAG, "inboundVideo windowMs=" + (current.ms - previous.ms)
                    + " framesReceived=" + delta(sameStream ? previous.received : UNKNOWN, current.received)
                    + " framesDecoded=" + delta(sameStream ? previous.decoded : UNKNOWN, current.decoded)
                    + " eglSwaps=" + delta(previous.swaps, current.swaps));
        }
        previous = current;
        // Chain only from a completed request: one in flight, no catch-up bursts or unbounded queue.
        main.postDelayed(sample, WINDOW_MS);
    }

    private static String delta(long before, long after) {
        return before < 0 || after < before ? "na" : Long.toString(after - before);
    }

    void close() {
        main.removeCallbacks(sample);
        pc = null;
        receiver = null;
        previous = null;
    }

    private static final class Sample {
        final long ms;
        final long swaps;
        String stream; // Opaque stats-object identity for reset detection only; never log it.
        long received = UNKNOWN;
        long decoded = UNKNOWN;

        Sample(RTCStatsReport report, long ms, long swaps) {
            this.ms = ms;
            this.swaps = swaps;
            if (report == null) return;
            for (RTCStats stat : report.getStatsMap().values()) {
                if (!"inbound-rtp".equals(stat.getType())) continue;
                Map<String, Object> fields = stat.getMembers();
                if (!"video".equals(fields.get("kind"))) continue;
                long rx = counter(fields.get("framesReceived"));
                long dec = counter(fields.get("framesDecoded"));
                if (rx == UNKNOWN && dec == UNKNOWN) continue;
                if (stream != null) {
                    // One negotiated video track. Don't invent a delta across ambiguous RTP series.
                    stream = null;
                    received = UNKNOWN;
                    decoded = UNKNOWN;
                    return;
                }
                stream = stat.getId();
                received = rx;
                decoded = dec;
            }
        }

        private static long counter(Object value) {
            return value instanceof Number number && number.longValue() >= 0 ? number.longValue() : UNKNOWN;
        }
    }
}
