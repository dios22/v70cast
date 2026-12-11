package dev.v70cast;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.Display;
import dev.v70cast.proto.Screen;

/** Captures the phone screen and fits it to the dash. */
final class ScreenSource implements Encoders.Picture, AutoCloseable {
    private final int W, H, oversample;
    private final Core core;
    private final HandlerThread thread = new HandlerThread("capture");
    private final Handler handler;
    private final DisplayManager displays;
    private final boolean fill;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private Image latest;
    private Bitmap raw;
    private int width, height, contentW, contentH, rawW, rawH;
    private boolean closed;

    ScreenSource(Core core, Screen screen) {
        W = screen.width;
        H = screen.height;
        oversample = screen.jpeg() ? 2 : 1; // the small dash looks sharper scaled down from double size
        this.core = core;
        fill = core.prefs.getBoolean("fill", false);
        displays = core.context.getSystemService(DisplayManager.class);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void start(MediaProjection p, Runnable revoked) {
        projection = p;
        p.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { core.main.post(revoked); }
            @Override public void onCapturedContentResize(int w, int h) { contentW = w; contentH = h; resize(); }
        }, handler);
        displays.registerDisplayListener(listener, handler);
        handler.post(this::resize);
    }

    private final DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
        public void onDisplayAdded(int id) { }
        public void onDisplayRemoved(int id) { }
        public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) { if (android.os.Build.VERSION.SDK_INT < 34) contentW = 0; resize(); } }
    };

    /** Fit lets Android letterbox for us; fill captures at the phone's own shape and crops the middle. Capture thread. */
    private synchronized void resize() {
        if (closed) return;
        DisplayMetrics m = new DisplayMetrics();
        displays.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m);
        int cw = contentW > 0 ? contentW : m.widthPixels, ch = contentH > 0 ? contentH : m.heightPixels, w = W * oversample, h = H * oversample;
        if (fill) {
            if (cw * H >= ch * W) w = (h * cw / ch) & ~1; else h = (w * ch / cw) & ~1;
        }
        if (w == width && h == height) return;
        width = w;
        height = h;
        ImageReader old = reader;
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::available, handler);
        try {
            if (display == null) display = projection.createVirtualDisplay("V70 Cast", w, h, m.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
            else { display.resize(w, h, m.densityDpi); display.setSurface(reader.getSurface()); }
        } catch (Exception e) { core.log("Screen capture failed: " + e); core.status("Screen capture failed"); }
        if (latest != null) { latest.close(); latest = null; }
        if (old != null) old.close();
        core.log("Capturing at " + w + "×" + h);
    }

    private synchronized void available(ImageReader r) {
        if (closed || r != reader) return;
        Image next = r.acquireLatestImage();
        if (next == null) return;
        if (latest != null) latest.close();
        latest = next;
    }

    /** Streaming thread. */
    @Override public synchronized boolean draw(Bitmap target, boolean force) {
        if (closed) return false;
        if (latest != null) copyLatest();
        else if (!force || raw == null) return false;
        int w = rawW, h = rawH, cropW = w, cropH = h;
        if (w * H >= h * W) cropW = h * W / H; else cropH = w * H / W;
        int x = (w - cropW) / 2, y = (h - cropH) / 2;
        new Canvas(target).drawBitmap(raw, new Rect(x, y, x + cropW, y + cropH), new Rect(0, 0, W, H), paint);
        return true;
    }

    private void copyLatest() {
        Image.Plane plane = latest.getPlanes()[0];
        int stride = plane.getRowStride() / plane.getPixelStride();
        rawW = latest.getWidth();
        rawH = latest.getHeight();
        if (raw == null || raw.getWidth() != stride || raw.getHeight() != rawH) {
            raw = Bitmap.createBitmap(stride, rawH, Bitmap.Config.ARGB_8888);
            raw.setHasAlpha(false);
        }
        try {
            java.nio.ByteBuffer pixels = plane.getBuffer();
            if (pixels.remaining() < raw.getByteCount()) { // some devices omit the last row's padding
                java.nio.ByteBuffer padded = java.nio.ByteBuffer.allocate(raw.getByteCount());
                padded.put(pixels);
                padded.rewind();
                pixels = padded;
            }
            raw.copyPixelsFromBuffer(pixels);
        } finally { latest.close(); latest = null; }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            displays.unregisterDisplayListener(listener);
            if (display != null) display.release();
            if (latest != null) latest.close();
            if (reader != null) reader.close();
        }
        if (projection != null) projection.stop();
        thread.quitSafely();
    }

    /** A moving pattern, to test the dash without capturing the screen. */
    static final class TestPattern implements Encoders.Picture {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int n;
        @Override public boolean draw(Bitmap target, boolean force) {
            int w = target.getWidth(), h = target.getHeight();
            Canvas c = new Canvas(target);
            int[] bars = {Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE, Color.BLACK};
            for (int i = 0; i < 8; i++) { p.setColor(bars[i]); c.drawRect(w * i / 8f, 0, w * (i + 1) / 8f, h, p); }
            p.setColor(Color.BLACK);
            c.drawRect(w * .15f, h * .35f, w * .85f, h * .65f, p);
            p.setColor(Color.WHITE);
            p.setTextSize(h / 9f);
            p.setTextAlign(Paint.Align.CENTER);
            c.drawText(w + "×" + h + "   " + n, w / 2f, h * .54f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(Color.RED);
            c.drawRect(2, 2, w - 2, h - 2, p); // shows whether the dash crops the edges
            p.setStyle(Paint.Style.FILL);
            c.drawCircle((n++ * 8) % w, h * .85f, h / 20f, p);
            return true;
        }
    }
}
