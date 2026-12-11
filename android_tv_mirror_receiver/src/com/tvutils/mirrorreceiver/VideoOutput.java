package com.tvutils.mirrorreceiver;

import android.content.Context;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import org.webrtc.EglBase;
import org.webrtc.GlRectDrawer;
import org.webrtc.RendererCommon;
import org.webrtc.SurfaceEglRenderer;

/** Protected Fit/Fill surface. Never read back, encode or save a displayed frame. */
final class VideoOutput extends SurfaceView implements RendererCommon.RendererEvents {
    // One session; only the EGL render thread writes, and a retired renderer is released before replacement.
    static final class Swaps {
        private volatile long count;
        private volatile long lastMs;

        private void record() {
            lastMs = SystemClock.elapsedRealtime();
            count++;
        }

        long lastMs() { return lastMs; }
        long count() { return count; }
    }

    final SurfaceEglRenderer renderer = new SurfaceEglRenderer("TVUtils");
    private boolean firstSwapReported; // EGL thread only, scoped to this surface.
    private int videoWidth;
    private int videoHeight;
    private boolean fillsScreen;

    VideoOutput(Context context) {
        super(context);
        setSecure(true);
        setFocusable(false);
    }

    void open(FrameLayout container, EglBase.Context context, Swaps swaps, Runnable firstDisplayed) {
        renderer.init(context, this, EglBase.CONFIG_PLAIN, new GlRectDrawer());
        // This is a completed EGL swapBuffers, not receipt, decoding or physical panel scan-out.
        renderer.addRenderListener(time -> {
            swaps.record();
            if (!firstSwapReported) {
                firstSwapReported = true;
                firstDisplayed.run(); // Enqueues on the main thread; no per-frame post.
            }
        });
        getHolder().addCallback(renderer);
        container.addView(this, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    }

    boolean fillsScreen() {
        return fillsScreen;
    }

    void setFillsScreen(boolean fill) {
        if (fillsScreen == fill) return;
        fillsScreen = fill;
        updateLayoutAspectRatio(getWidth(), getHeight());
        requestLayout();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        // In Fit, size the surface to the whole picture. In Fill, leave the
        // surface screen-sized and let the renderer center-crop its texture.
        if (!fillsScreen && videoWidth > 0 && videoHeight > 0 && width > 0 && height > 0) {
            double scale = Math.min((double) width / videoWidth, (double) height / videoHeight);
            width = Math.max(1, (int) Math.round(videoWidth * scale));
            height = Math.max(1, (int) Math.round(videoHeight * scale));
        }
        setMeasuredDimension(width, height);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        updateLayoutAspectRatio(width, height);
    }

    private void updateLayoutAspectRatio(int width, int height) {
        // SurfaceEglRenderer's surfaceChanged callback does not set the ratio.
        // Zero uses the original frame aspect ratio in the fitted surface.
        renderer.setLayoutAspectRatio(fillsScreen && width > 0 && height > 0
                ? (float) width / height : 0f);
    }

    @Override public void onFirstFrameRendered() {
        // A frame entering the renderer alone is not evidence of display.
    }

    @Override public void onFrameResolutionChanged(int width, int height, int rotation) {
        post(() -> {
            videoWidth = rotation % 180 == 0 ? width : height;
            videoHeight = rotation % 180 == 0 ? height : width;
            requestLayout();
        });
    }

    void close() {
        getHolder().removeCallback(renderer);
        if (getParent() instanceof FrameLayout) ((FrameLayout) getParent()).removeView(this);
        renderer.release();
    }
}
