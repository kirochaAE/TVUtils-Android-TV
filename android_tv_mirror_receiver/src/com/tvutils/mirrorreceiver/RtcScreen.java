package com.tvutils.mirrorreceiver;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.FrameLayout;

import org.webrtc.AudioTrack;
import org.webrtc.CandidatePairChangeEvent;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.Logging;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Own all native wrappers on the main thread. JNI callbacks only enqueue work there. */
final class RtcScreen implements PeerConnection.Observer {
    interface Events {
        void connected();
        void displayed();
        void failed(String reason);
    }

    private static final long RECOVERY_MS = 5_000;
    private static final String LOST = "The LAN video connection was lost.";
    private static boolean initialized;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final VideoOutput.Swaps swaps = new VideoOutput.Swaps();
    private final InboundVideoWindow videoWindow = new InboundVideoWindow(main, swaps);
    private final Runnable recoveryTimeout = () -> fail(LOST);
    private final Events events;
    private final LanInterface lan;
    private final String peerIp;
    private final CompletableFuture<String> answer;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private JavaAudioDeviceModule audioDevice;
    private EglBase egl;
    private FrameLayout container;
    private VideoOutput output;
    private RtpReceiver videoReceiver;
    private VideoTrack track;
    private AudioTrack audioTrack;
    private boolean appAudio;
    private boolean closed;
    private boolean localSet;
    private boolean wireAnswered;
    private boolean iceConnected;
    private boolean dtlsConnected;
    private boolean pairAllowed;
    private boolean attached;
    private boolean swapConfirmed;
    private boolean everDisplayed;
    private boolean fillsScreen;
    private long recoveryDeadlineMs;

    RtcScreen(LanInterface lan, String peerIp, CompletableFuture<String> answer, Events events) {
        this.lan = lan;
        this.peerIp = peerIp;
        this.answer = answer;
        this.events = events;
    }

    void start(FrameLayout container, String authenticatedOffer) {
        // InviteServer already authenticated the profile and validated the exact media lines.
        this.container = container;
        appAudio = authenticatedOffer.contains("\r\nm=audio ");
        Context app = container.getContext().getApplicationContext();
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                    .setEnableInternalTracer(false)
                    .setInjectableLogger((text, severity, tag) -> {}, Logging.Severity.LS_NONE)
                    .createInitializationOptions());
            initialized = true;
        }
        egl = EglBase.create();
        openOutput(); // Keep renderer initialization failures on the original startup path.
        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();
        options.networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR
                | PeerConnectionFactory.Options.ADAPTER_TYPE_VPN | PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK
                | PeerConnectionFactory.Options.ADAPTER_TYPE_ANY | (lan.ethernet
                ? PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI : PeerConnectionFactory.Options.ADAPTER_TYPE_ETHERNET);
        // Codec capability negotiation uses the native factory. No sender track, source or capturer is created.
        JavaAudioDeviceModule.Builder audioBuilder = JavaAudioDeviceModule.builder(app);
        if (appAudio) {
            audioBuilder.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
        }
        audioDevice = audioBuilder.createAudioDeviceModule();
        audioDevice.setAudioRecordEnabled(false);
        audioDevice.setMicrophoneMute(true);
        audioDevice.setSpeakerMute(true);
        factory = PeerConnectionFactory.builder().setOptions(options).setAudioDeviceModule(audioDevice)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), false, false))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                .createPeerConnectionFactory();
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(Collections.emptyList());
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        config.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        config.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        config.disableIPv6OnWifi = true;
        config.maxIPv6Networks = 0;
        config.enableIceGatheringOnAnyAddressPorts = false;
        pc = factory.createPeerConnection(config, this);
        if (pc == null) throw new IllegalStateException("Peer connection unavailable");
        pc.setAudioRecording(false);
        pc.setAudioPlayout(false);
        pc.setRemoteDescription(new Description() {
            @Override public void onSetSuccess() { enqueue(RtcScreen.this::createAnswer); }
        }, new SessionDescription(SessionDescription.Type.OFFER, authenticatedOffer));
    }

    private void createAnswer() {
        // Get the wrappers once; getTransceivers() again would dispose these cached handles.
        List<RtpTransceiver> transceivers = pc.getTransceivers();
        if (transceivers.size() != (appAudio ? 2 : 1)) {
            fail();
            return;
        }
        MediaStreamTrack video = receiveOnly(transceivers.get(0), MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO);
        if (!(video instanceof VideoTrack)) {
            fail();
            return;
        }
        track = (VideoTrack) video;
        videoReceiver = transceivers.get(0).getReceiver();
        if (appAudio) {
            MediaStreamTrack sound = receiveOnly(transceivers.get(1), MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);
            if (!(sound instanceof AudioTrack) || !sound.setEnabled(false)) {
                fail();
                return;
            }
            audioTrack = (AudioTrack) sound;
        }
        pc.createAnswer(new Description() {
            @Override public void onCreateSuccess(SessionDescription sdp) {
                enqueue(() -> pc.setLocalDescription(new Description() {
                    @Override public void onSetSuccess() {
                        enqueue(() -> {
                            localSet = true;
                            publishIfGathered();
                        });
                    }
                }, sdp));
            }
        }, new MediaConstraints());
    }

    private static MediaStreamTrack receiveOnly(RtpTransceiver transceiver, MediaStreamTrack.MediaType type) {
        if (transceiver.getMediaType() != type || transceiver.getSender().track() != null
                || !transceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)) return null;
        return transceiver.getReceiver().track();
    }

    private void publishIfGathered() {
        if (!localSet || answer.isDone() || pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) return;
        SessionDescription local = pc.getLocalDescription();
        if (local == null || local.type != SessionDescription.Type.ANSWER) {
            fail();
            return;
        }
        // The invite worker validates and filters this answer under the authenticated offer's profile.
        answer.complete(local.description);
    }

    void answerSent() {
        wireAnswered = true;
        attachIfReady();
    }

    long lastDisplayedFrameMs() {
        return swaps.lastMs();
    }

    boolean hasConfirmedSwap() {
        return swapConfirmed;
    }

    private boolean mayPresent() {
        return !closed && wireAnswered && iceConnected && dtlsConnected && pairAllowed;
    }

    private void openOutput() {
        VideoOutput next = new VideoOutput(container.getContext());
        output = next;
        next.open(container, egl.getEglBaseContext(), swaps, () -> enqueue(() -> firstDisplayed(next)));
        next.setFillsScreen(fillsScreen);
    }

    private void attachIfReady() {
        if (!mayPresent() || recoveryDeadlineMs != 0 || attached || track == null) return;
        if (output == null) openOutput(); // Recovered transport gets a new surface and first-swap listener.
        track.addSink(output.renderer);
        attached = true;
        if (!everDisplayed) {
            events.connected();
            videoWindow.start(pc, videoReceiver);
        }
    }

    private void firstDisplayed(VideoOutput source) {
        if (source != output || !mayPresent() || !attached) return;
        // Only this attachment's first EGL swap may authorize audio or a subsequent grace window.
        if (audioTrack != null) {
            if (!audioTrack.setEnabled(true)) {
                fail();
                return;
            }
            pc.setAudioPlayout(true);
            audioDevice.setSpeakerMute(false);
        }
        swapConfirmed = true;
        if (!everDisplayed) {
            everDisplayed = true;
            events.displayed();
        }
    }

    @Override public void onSelectedCandidatePairChanged(CandidatePairChangeEvent change) {
        boolean allowed = change != null && change.local != null && change.remote != null
                && MirrorSdp.hostCandidate(change.local.sdp, lan.address.getHostAddress())
                && MirrorSdp.hostCandidate(change.remote.sdp, peerIp);
        enqueue(() -> {
            pairAllowed = allowed;
            if (!allowed) fail("Video connection was not on the invited LAN addresses.");
            else attachIfReady();
        });
    }

    @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
        long observedMs = SystemClock.elapsedRealtime();
        enqueue(() -> {
            boolean wasConnected = dtlsConnected;
            dtlsConnected = state == PeerConnection.PeerConnectionState.CONNECTED;
            switch (state) {
                case FAILED, CLOSED -> fail(LOST);
                case DISCONNECTED -> disconnected(observedMs);
                default -> transportUpdated(wasConnected && !dtlsConnected);
            }
        });
    }

    @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
        long observedMs = SystemClock.elapsedRealtime();
        enqueue(() -> {
            boolean wasConnected = iceConnected;
            iceConnected = state == PeerConnection.IceConnectionState.CONNECTED
                    || state == PeerConnection.IceConnectionState.COMPLETED;
            switch (state) {
                case FAILED, CLOSED -> fail(LOST);
                case DISCONNECTED -> disconnected(observedMs);
                default -> transportUpdated(wasConnected && !iceConnected);
            }
        });
    }

    private void disconnected(long observedMs) {
        long now = SystemClock.elapsedRealtime();
        if (recoveryDeadlineMs != 0) {
            if (now >= recoveryDeadlineMs) fail(LOST);
            return; // A second observer or repeated DISCONNECTED cannot extend the window.
        }
        if (!wireAnswered || !pairAllowed || !attached || !swapConfirmed || now >= observedMs + RECOVERY_MS) {
            fail(LOST);
            return;
        }
        recoveryDeadlineMs = observedMs + RECOVERY_MS;
        main.postDelayed(recoveryTimeout, recoveryDeadlineMs - now);
        swapConfirmed = false;
        if (audioTrack != null) {
            audioDevice.setSpeakerMute(true);
            pc.setAudioPlayout(false);
            if (!audioTrack.setEnabled(false)) {
                fail();
                return;
            }
        }
        // Retire the surface and its pending buffers. Keep the authenticated PC, not its old picture.
        VideoOutput retired = output;
        track.removeSink(retired.renderer);
        attached = false;
        fillsScreen = retired.fillsScreen();
        output = null;
        retired.close();
    }

    private void transportUpdated(boolean leftConnected) {
        if (recoveryDeadlineMs != 0) {
            if (SystemClock.elapsedRealtime() >= recoveryDeadlineMs) {
                fail(LOST);
                return;
            }
            if (!mayPresent()) return; // ICE and aggregate ICE/DTLS must both be healthy.
            main.removeCallbacks(recoveryTimeout);
            recoveryDeadlineMs = 0;
        } else if (leftConnected) {
            fail(LOST); // Only an explicit DISCONNECTED on a presenting peer earns grace.
            return;
        }
        attachIfReady();
    }

    @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) enqueue(this::publishIfGathered);
    }

    @Override public void onDataChannel(DataChannel channel) { enqueue(this::fail); }
    @Override public void onRemoveTrack(RtpReceiver receiver) { enqueue(() -> fail("The sender stopped sharing.")); }
    @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
    @Override public void onIceConnectionReceivingChange(boolean receiving) {}
    @Override public void onIceCandidate(IceCandidate candidate) {} // Complete SDP only; no trickle.
    @Override public void onIceCandidatesRemoved(IceCandidate[] removed) {}
    @Override public void onAddStream(MediaStream stream) {}
    @Override public void onRemoveStream(MediaStream stream) {}
    @Override public void onRenegotiationNeeded() {} // New negotiation requires a fresh invite.

    private abstract class Description implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String details) { enqueue(RtcScreen.this::fail); }
        @Override public void onSetFailure(String details) { enqueue(RtcScreen.this::fail); }
    }

    private void enqueue(Runnable callback) {
        main.post(() -> {
            if (!closed) {
                try {
                    callback.run();
                } catch (RuntimeException | LinkageError incompatible) {
                    fail();
                }
            }
        });
    }

    private void fail() {
        fail("The devices could not negotiate the requested receive-only tracks.");
    }

    private void fail(String reason) {
        if (closed) return;
        try {
            close();
        } finally {
            events.failed(reason);
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(recoveryTimeout);
        videoWindow.close();
        answer.cancel(false);
        try {
            if (audioDevice != null) audioDevice.setSpeakerMute(true);
            if (pc != null) pc.setAudioPlayout(false);
            if (attached) track.removeSink(output.renderer);
        } finally {
            try {
                if (pc != null) pc.dispose(); // Owns all transceivers and their cached tracks.
                if (factory != null) factory.dispose();
            } finally {
                if (audioDevice != null) audioDevice.release();
                if (output != null) output.close();
                if (egl != null) egl.release();
            }
        }
    }
}
