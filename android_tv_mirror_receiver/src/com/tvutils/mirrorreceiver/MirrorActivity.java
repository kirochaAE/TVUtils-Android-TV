package com.tvutils.mirrorreceiver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.CompletableFuture;

/** A foreground receiver. Invites require a focused manual action or an in-process shell grant. */
public final class MirrorActivity extends Activity implements InviteServer.Events {
    private static final int INK = Color.rgb(19, 38, 52);
    private static final int PAPER = Color.rgb(242, 251, 248);
    private static final int MINT = Color.rgb(112, 228, 182);
    private static final int MUTED = Color.rgb(192, 212, 209);
    // From the authenticated offer, iOS can still spend 30s exchanging the answer,
    // 20s connecting, 60s in the picker and 12s starting capture. Allow another 15s
    // for encoding, LAN delivery and the first frame to appear on the TV.
    private static final long FIRST_FRAME_MS = (30 + 20 + 60 + 12 + 15) * 1_000L;
    private static final long FRAME_IDLE_MS = 60_000;
    private static final long SESSION_MS = 30 * 60_000;
    private static final long CONTROLS_MS = 5_000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback networkCallback;
    private FrameLayout root;
    private FrameLayout video;
    private LinearLayout row;
    private LinearLayout panel;
    private TextView heading;
    private TextView details;
    private InviteQr.Display invitation;
    private TextView timer;
    private Button action;
    private Button pictureMode;
    private boolean foreground;
    private boolean checkPreparedOnFocus = true;
    private boolean manualPending;
    private boolean bound;
    private boolean displayed;
    private LanInterface lan;
    private InviteServer server;
    private RtcScreen rtc;
    private long expires;
    private long firstFrameDeadline;
    private boolean answerSent;
    private final Runnable hideControls = this::hideMirrorControls;
    private int armedKey = KeyEvent.KEYCODE_UNKNOWN;
    private int armedDevice;
    private long armedDownTime;
    private Button armedButton;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setIntent(new Intent()); // Never interpret extras, a history entry or a deep link as consent.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        connectivity = getSystemService(ConnectivityManager.class);
        buildUi();
        idle("On your iPhone, open the compatible TVUtils sender. Keep both devices on the same local Wi-Fi or Ethernet network.");
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(INK);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        video = new FrameLayout(this);
        video.setBackgroundColor(Color.BLACK);
        video.setOnClickListener(v -> {
            if (displayed && row.getVisibility() != View.VISIBLE) showMirrorControls();
        });
        root.addView(video, new FrameLayout.LayoutParams(-1, -1));
        row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(row);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.addView(panel);
        invitation = new InviteQr.Display(this);
        LinearLayout.LayoutParams qrLayout = new LinearLayout.LayoutParams(0, -1, 1f);
        qrLayout.leftMargin = dp(24);
        row.addView(invitation, qrLayout);
        TextView eyebrow = label(15, MINT, true);
        eyebrow.setLetterSpacing(.12f);
        eyebrow.setText("TVUTILS  /  LOCAL MIRROR");
        panel.addView(eyebrow);
        heading = label(32, PAPER, true);
        panel.addView(heading);
        details = label(19, MUTED, false);
        panel.addView(details);
        timer = label(15, MUTED, false);
        panel.addView(timer);
        pictureMode = new Button(this);
        pictureMode.setAllCaps(false);
        pictureMode.setMinHeight(dp(48));
        pictureMode.setMinWidth(dp(120));
        pictureMode.setTextSize(16);
        pictureMode.setVisibility(View.GONE);
        LinearLayout.LayoutParams pictureLayout = new LinearLayout.LayoutParams(-2, -2);
        pictureLayout.setMarginStart(dp(16));
        panel.addView(pictureMode, pictureLayout);
        pictureMode.setOnFocusChangeListener((v, focused) -> styleButton(pictureMode, focused));
        pictureMode.setOnClickListener(v -> changePictureMode());
        action = new Button(this);
        action.setAllCaps(false);
        action.setTextSize(19);
        action.setFocusable(true);
        action.setMinWidth(dp(160));
        action.setMinHeight(dp(48));
        LinearLayout.LayoutParams buttonLayout = new LinearLayout.LayoutParams(-2, -2);
        buttonLayout.topMargin = dp(8);
        panel.addView(action, buttonLayout);
        action.setOnFocusChangeListener((v, focused) -> styleButton(action, focused));
        action.setOnClickListener(v -> {
            if (server != null) stop("Stopped. The invite and the video connection are closed.");
            else if (canOpenInvite()) startInvite(false);
        });
        setContentView(root);
        styleButton(action, action.hasFocus());
    }

    private TextView label(int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setTextColor(color);
        view.setTextSize(sp);
        view.setPadding(0, dp(2), 0, dp(2));
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void styleButton(Button button, boolean focused) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(focused ? MINT : Color.rgb(41, 65, 76));
        background.setCornerRadius(dp(9));
        background.setStroke(dp(2), focused ? PAPER : MUTED);
        button.setBackground(background);
        button.setTextColor(focused ? INK : PAPER);
    }

    private void layoutPanel(boolean compact) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(compact ? -2 : -1, compact ? -2 : -1,
                compact ? Gravity.END | Gravity.TOP : Gravity.CENTER);
        params.setMargins(dp(compact ? 28 : 0), dp(compact ? 20 : 0), dp(compact ? 28 : 0), 0);
        row.setLayoutParams(params);
        panel.setOrientation(compact ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        panel.setGravity(compact ? Gravity.CENTER_VERTICAL : Gravity.START | Gravity.CENTER_VERTICAL);
        panel.setLayoutParams(compact ? new LinearLayout.LayoutParams(-2, -2)
                : new LinearLayout.LayoutParams(0, -2, 1f));
        if (compact) {
            GradientDrawable card = new GradientDrawable();
            card.setColor(Color.argb(240, 19, 38, 52));
            card.setCornerRadius(dp(16));
            card.setStroke(dp(1), Color.rgb(76, 104, 108));
            row.setBackground(card);
            row.setPadding(dp(18), dp(5), dp(5), dp(5));
        } else {
            row.setBackgroundColor(INK);
            row.setPadding(dp(42), dp(20), dp(42), dp(20));
        }
        panel.getChildAt(0).setVisibility(compact ? View.GONE : View.VISIBLE);
        heading.setTextSize(compact ? 16 : 32);
        details.setVisibility(compact ? View.GONE : View.VISIBLE);
        timer.setVisibility(compact ? View.GONE : View.VISIBLE);
        pictureMode.setVisibility(compact ? View.VISIBLE : View.GONE);
        if (compact) updatePictureModeLabel(false);
        LinearLayout.LayoutParams button = (LinearLayout.LayoutParams) action.getLayoutParams();
        button.setMarginStart(compact ? dp(16) : 0);
        button.topMargin = compact ? 0 : dp(8);
        action.setLayoutParams(button);
        action.setMinWidth(dp(compact ? 80 : 160));
        action.setTextSize(compact ? 16 : 19);
        action.setContentDescription(compact ? "Stop screen mirroring" : null);
    }

    private void idle(String message) {
        row.setVisibility(View.VISIBLE);
        setRevealTarget(false);
        layoutPanel(false);
        video.setVisibility(View.INVISIBLE);
        heading.setText("Ready to receive");
        details.setText(message);
        invitation.hide();
        timer.setText("Not listening  ·  No screen is being received");
        action.setText("Show QR Code");
        action.requestFocus();
    }

    // When the panel is gone, the video is a non-destructive focus and accessibility target.
    private void setRevealTarget(boolean enabled) {
        video.setClickable(enabled);
        video.setFocusableInTouchMode(enabled);
        video.setFocusable(enabled);
        video.setContentDescription(enabled ? "Show mirroring controls" : null);
        video.setImportantForAccessibility(enabled ? View.IMPORTANT_FOR_ACCESSIBILITY_YES
                : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    private void clearControlPress() {
        armedKey = KeyEvent.KEYCODE_UNKNOWN;
        if (armedButton != null) armedButton.setPressed(false);
        armedButton = null;
    }

    private void cancelControlWork() {
        ui.removeCallbacks(hideControls);
        row.animate().cancel();
        row.setAlpha(1f);
        row.setTranslationY(0f);
        clearControlPress();
    }

    private void scheduleControlHide() {
        ui.removeCallbacks(hideControls);
        ui.postDelayed(hideControls, CONTROLS_MS);
    }

    private void changePictureMode() {
        if (!displayed || !foreground || !hasWindowFocus() || row.getVisibility() != View.VISIBLE) return;
        // VideoOutput is the only child of the dedicated container while a session is displaying.
        if (!(video.getChildAt(0) instanceof VideoOutput output)) return;
        boolean fill = !output.fillsScreen();
        output.setFillsScreen(fill);
        updatePictureModeLabel(fill);
        scheduleControlHide();
    }

    private void updatePictureModeLabel(boolean fill) {
        pictureMode.setText(fill ? "Fit screen" : "Fill screen");
        pictureMode.setContentDescription(fill
                ? "Fit screen, show the entire picture" : "Fill screen, crop the edges");
        styleButton(pictureMode, pictureMode.hasFocus());
    }

    private void showMirrorControls() {
        if (!displayed || !foreground || !hasWindowFocus()) return;
        if (row.getVisibility() != View.VISIBLE) {
            row.setAlpha(0f);
            row.setTranslationY(-dp(4));
            row.setVisibility(View.VISIBLE);
            row.animate().alpha(1f).translationY(0f).setDuration(140).start();
        }
        if (!action.hasFocus() && !pictureMode.hasFocus()) action.requestFocus();
        setRevealTarget(false);
        scheduleControlHide();
    }

    private void hideMirrorControls() {
        if (!displayed) return;
        cancelControlWork();
        setRevealTarget(true);
        video.requestFocus();
        row.setVisibility(View.GONE);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        boolean confirm = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A
                || key == KeyEvent.KEYCODE_SPACE;
        boolean arrow = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                || key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
        if (!displayed || !foreground || !hasWindowFocus() || !event.hasNoModifiers() || !(confirm || arrow)) {
            return super.dispatchKeyEvent(event); // Includes Back, Home, media and volume keys.
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && !event.isLongPress()) {
            boolean wasVisible = row.getVisibility() == View.VISIBLE;
            Button selected = wasVisible && pictureMode.hasFocus() ? pictureMode
                    : wasVisible && action.hasFocus() ? action : null;
            clearControlPress();
            showMirrorControls();
            if (arrow && wasVisible && !event.isCanceled()) {
                boolean towardStart = key == KeyEvent.KEYCODE_DPAD_LEFT;
                boolean towardEnd = key == KeyEvent.KEYCODE_DPAD_RIGHT;
                if (panel.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
                    boolean swap = towardStart;
                    towardStart = towardEnd;
                    towardEnd = swap;
                }
                if (towardStart) pictureMode.requestFocus();
                if (towardEnd) action.requestFocus();
            }
            // Require a fresh press on the same visible control, never just a reveal.
            if (confirm && selected != null && !event.isCanceled()) {
                armedKey = key;
                armedDevice = event.getDeviceId();
                armedDownTime = event.getDownTime();
                armedButton = selected;
                selected.setPressed(true);
            }
        } else {
            long duration = event.getEventTime() - armedDownTime;
            Button selected = armedButton;
            boolean click = event.getAction() == KeyEvent.ACTION_UP && selected != null && armedKey == key
                    && armedDevice == event.getDeviceId() && armedDownTime == event.getDownTime()
                    && !event.isCanceled() && event.getRepeatCount() == 0
                    && duration >= 0 && duration < ViewConfiguration.getLongPressTimeout()
                    && selected.hasFocus() && row.getVisibility() == View.VISIBLE;
            clearControlPress();
            if (click) selected.performClick();
        }
        return true; // Never deliver a reveal, repeat or unmatched release to the focused Button.
    }

    private boolean canOpenInvite() {
        return server == null && foreground && hasWindowFocus() && !isFinishing() && !isDestroyed();
    }

    private void checkPrepared() {
        if (!checkPreparedOnFocus || !canOpenInvite()) return;
        // One check per launch/return to the receiver; a later focus twitch while already
        // visible must not race ahead of the sender's forthcoming explicit activity start.
        checkPreparedOnFocus = false;
        startInvite(true);
    }

    private void startInvite(boolean prepared) {
        try {
            if (prepared) {
                server = ReceiverInvites.takePrepared(connectivity, this);
                if (server == null) return;
            } else {
                LanInterface current = LanInterface.current(connectivity);
                if (current == null) {
                    idle("No supported private IPv4 LAN. Connect the TV to Wi-Fi or Ethernet without a VPN.");
                    return;
                }
                server = ReceiverInvites.createManual(current, this);
                if (server == null) {
                    idle("Another invite is being prepared. Wait a moment before creating a manual invite.");
                    return;
                }
            }
            lan = server.lan;
            manualPending = !prepared;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            heading.setText("Opening invitation…");
            details.setText(prepared ? "Opening the connection requested by TVUtils."
                    : "Creating a one-use QR code for this TV.");
            timer.setText("");
            action.setText(prepared ? "Stop" : "Cancel invite");
            watchNetwork();
            expires = SystemClock.elapsedRealtime() + InviteServer.INVITE_MS;
            server.start();
            tick.run();
        } catch (RuntimeException unavailable) {
            stop("Could not open the receiver on this network.");
        }
    }

    private void watchNetwork() {
        networkCallback = new ConnectivityManager.NetworkCallback() {
            private void recheck() {
                if (networkCallback == this && server != null && !lan.isCurrent(connectivity)) {
                    stop("The TV’s network changed. Create a new invite on the same LAN.");
                }
            }
            @Override public void onLost(Network network) { recheck(); }
            @Override public void onAvailable(Network network) { recheck(); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { recheck(); }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties links) { recheck(); }
        };
        connectivity.registerDefaultNetworkCallback(networkCallback, ui);
    }

    @Override public void listening(InviteServer source, InviteQr qr) {
        ui.post(() -> {
            if (server != source || !foreground) {
                if (qr != null) qr.clear();
                return;
            }
            if (qr == null) {
                invitation.hide();
                heading.setText("Waiting for your iPhone");
                details.setText("Continue in TVUtils on your iPhone. Choose Stop to close this invitation.");
                return;
            }
            // A queued listening event cannot resurrect an expired or consumed credential.
            if (!manualPending || !qr.available() || SystemClock.elapsedRealtime() >= expires) {
                qr.clear();
                return;
            }
            heading.setText("Scan to mirror");
            details.setText("In TVUtils on your iPhone, scan this one-use QR code. "
                    + "Keep both devices on the same local network.");
            invitation.show(qr);
        });
    }

    @Override public void offer(InviteServer source, String sdp, String peerIp, CompletableFuture<String> answer) {
        ui.post(() -> {
            if (server != source || !foreground) return;
            boolean wasVisible = invitation.getVisibility() == View.VISIBLE;
            manualPending = false;
            invitation.hide();
            action.setText("Stop");
            long now = SystemClock.elapsedRealtime();
            expires = now + SESSION_MS;
            firstFrameDeadline = now + FIRST_FRAME_MS;
            if (wasVisible) {
                // Let the cleared frame traverse before synchronous native startup can block the UI.
                root.postOnAnimation(() -> ui.post(() -> beginOffer(source, sdp, peerIp, answer)));
            } else {
                beginOffer(source, sdp, peerIp, answer);
            }
        });
    }

    private void beginOffer(InviteServer source, String sdp, String peerIp, CompletableFuture<String> answer) {
        if (server != source || !foreground) return;
        try {
            if (!lan.isCurrent(connectivity) || !connectivity.bindProcessToNetwork(lan.network)) {
                stop("The invited network is no longer available.");
                return;
            }
            bound = true;
            heading.setText("Sender authenticated");
            details.setText("Connecting over your local network. Waiting for the first frame.");
            video.setVisibility(View.VISIBLE);
            rtc = new RtcScreen(lan, peerIp, answer, new RtcScreen.Events() {
                @Override public void connected() {
                    heading.setText("Video connected");
                    details.setText("Waiting for the first displayed frame…");
                }
                @Override public void displayed() {
                    displayed = true;
                    layoutPanel(true);
                    heading.setText("Displaying iPhone screen");
                    hideMirrorControls();
                    showMirrorControls(); // VideoOutput reported its first actual EGL buffer swap.
                }
                @Override public void failed(String reason) { stop(reason); }
            });
            rtc.start(video, sdp);
        } catch (RuntimeException | LinkageError unavailable) {
            stop("WebRTC video is unavailable on this TV. No screen is being received.");
        }
    }

    @Override public void answered(InviteServer source) {
        ui.post(() -> {
            if (server != source || rtc == null) return;
            answerSent = true;
            heading.setText("Answer sent");
            details.setText("Establishing a direct, encrypted LAN video connection…");
            rtc.answerSent();
        });
    }

    @Override public void failed(InviteServer source, String reason) {
        ui.post(() -> {
            if (server == source) stop(reason);
        });
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (server == null) return;
            long now = SystemClock.elapsedRealtime();
            long ms = expires - now;
            if (ms <= 0) {
                stop(rtc == null ? "Invite expired. Create a new one when you’re ready."
                        : "The 30-minute session ended. Create a new invite to continue.");
                return;
            }
            if (rtc != null && !displayed && (now >= firstFrameDeadline
                    || (!answerSent && now >= firstFrameDeadline - FIRST_FRAME_MS + InviteServer.ANSWER_MS))) {
                stop("No video was displayed before the connection timed out. Check both devices’ LAN and try again.");
                return;
            }
            if (displayed && rtc != null) {
                long sinceFrame = now - rtc.lastDisplayedFrameMs();
                if (sinceFrame >= FRAME_IDLE_MS) {
                    stop("No new video frame for 60 seconds. Create a new invite to continue.");
                    return;
                }
                String state = sinceFrame >= 15_000 ? "No new frame for 15 seconds"
                        : rtc.hasConfirmedSwap() ? "Displaying iPhone screen" : "Waiting for video to resume…";
                if (!state.contentEquals(heading.getText())) heading.setText(state);
            }
            if (rtc == null) timer.setText("Invite expires in " + ((ms + 999) / 1000) + " seconds");
            else if (!displayed) timer.setText("The TV will stop if a video connection is not established.");
            ui.postDelayed(this, manualPending ? Math.min(ms, 500) : 500);
        }
    };

    private void stop(String reason) {
        cancelControlWork();
        InviteServer closing = server;
        server = null; // Invalidate every queued callback before closing its sockets/native session.
        manualPending = false;
        invitation.hide();
        if (closing != null) closing.close();
        ui.removeCallbacks(tick);
        video.setVisibility(View.INVISIBLE);
        if (networkCallback != null) {
            try {
                connectivity.unregisterNetworkCallback(networkCallback);
            } catch (IllegalArgumentException ignored) {
                // Registration itself may have failed.
            }
            networkCallback = null;
        }
        RtcScreen previous = rtc;
        rtc = null;
        try {
            if (previous != null) previous.close();
        } finally {
            if (bound) connectivity.bindProcessToNetwork(null);
            bound = false;
            lan = null;
            displayed = false;
            answerSent = false;
            ReceiverInvites.release(closing);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            idle(reason);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        checkPrepared();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(new Intent()); // Even a warm launch carries no authorization in the Intent.
        checkPreparedOnFocus = true;
        checkPrepared();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) checkPrepared();
        else if (manualPending) stop("Invite cancelled when the receiver lost focus.");
        else if (displayed) hideMirrorControls();
    }

    @Override protected void onPause() {
        foreground = false;
        if (server != null) stop("Stopped when the receiver left the foreground.");
        super.onPause();
    }

    @Override protected void onStop() {
        if (server != null) stop("Receiver stopped.");
        ReceiverInvites.discardPending();
        checkPreparedOnFocus = true;
        super.onStop();
    }

    @Override public void onBackPressed() {
        ReceiverInvites.discardPending();
        if (server != null) stop("Receiver closed.");
        finish();
    }

    @Override protected void onDestroy() {
        if (server != null) stop("Receiver closed.");
        super.onDestroy();
    }
}
