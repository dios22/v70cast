package dev.v70cast;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.SystemClock;
import dev.v70cast.proto.DashLink;
import dev.v70cast.proto.H264Rtp;
import dev.v70cast.proto.Screen;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Turns pictures into what each dash understands. One instance per connection, used only on its streaming thread. */
final class Encoders {
    interface Picture {
        /** Draws the newest picture. False if nothing changed; `force` redraws the last one even so. */
        boolean draw(Bitmap target, boolean force);
    }
    private static final long REPEAT_MS = 500;

    static DashLink.Frames create(Screen screen, Picture picture, Core core) {
        return screen.jpeg() ? new Jpeg(screen, picture) : new H264(screen, picture, core);
    }

    private static final class Jpeg implements DashLink.Frames {
        private final Picture picture;
        private final Bitmap bitmap;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);
        private byte[] last;
        private DashLink.Frame ready;
        private long at;

        Jpeg(Screen s, Picture p) { picture = p; bitmap = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888); }

        @Override public void capture() {
            long now = SystemClock.elapsedRealtime();
            if (picture.draw(bitmap, last == null)) {
                buffer.reset();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, buffer);
                last = buffer.toByteArray();
            } else if (last == null || now - at < REPEAT_MS) return;
            at = now;
            ready = new DashLink.Frame(last, true);
        }
        @Override public DashLink.Frame poll() { DashLink.Frame f = ready; ready = null; return f; }
        @Override public void requestKey() { }
        @Override public void close() { }
    }

    private static final class H264 implements DashLink.Frames {
        private final Screen screen;
        private final Picture picture;
        private final Core core;
        private final Bitmap bitmap;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private MediaCodec codec;
        private GpuEncoderSurface gpu;
        private byte[] parameters = new byte[0];
        private boolean drawn, wantKey, pending;
        private long began, submittedAt, keyAt;
        private int inFlight;

        H264(Screen s, Picture p, Core c) { screen = s; picture = p; core = c; bitmap = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888); }

        /** The GPU upload is bound to the thread that creates it, so this waits for the first picture. */
        private void open() {
            try { configure(true); }
            catch (Exception e) {
                core.log("Encoder refused Baseline 3.1, using its default: " + e.getMessage());
                close();
                try { configure(false); } catch (Exception f) { throw new IllegalStateException("no usable H.264 encoder", f); }
            }
            began = SystemClock.elapsedRealtime();
            core.log("H.264 encoder " + codec.getName() + ", " + screen.width + "×" + screen.height + " at " + screen.fps + " fps");
        }

        private void configure(boolean strict) throws IOException {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, screen.width, screen.height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, Screen.H264_BITRATE);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, screen.fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger(MediaFormat.KEY_LATENCY, 1);
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            if (strict) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            gpu = new GpuEncoderSurface(codec.createInputSurface(), screen.width, screen.height);
            codec.start();
        }

        @Override public void capture() {
            long now = SystemClock.elapsedRealtime();
            boolean fresh = picture.draw(bitmap, !drawn);
            drawn |= fresh;
            if (!drawn || (!fresh && !wantKey && now - submittedAt < REPEAT_MS)) return;
            if (codec == null) open();
            if (inFlight >= 2 && now - submittedAt < 1000) { pending |= fresh; return; } // the encoder is behind
            if (inFlight >= 2) inFlight = 0;
            if (wantKey || now - keyAt >= 500) { // the dash joins and recovers on key pictures
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
                wantKey = false;
                keyAt = now;
            }
            gpu.submit(bitmap, (now - began) * 1000, fresh || pending);
            pending = false;
            submittedAt = now;
            inFlight++;
        }
        @Override public DashLink.Frame poll() {
            if (codec == null) return null;
            while (true) {
                int i = codec.dequeueOutputBuffer(info, 0);
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return null;
                if (i < 0) continue;
                byte[] data = new byte[info.size];
                ByteBuffer b = codec.getOutputBuffer(i);
                if (b != null) { b.position(info.offset); b.get(data); }
                int flags = info.flags;
                codec.releaseOutputBuffer(i, false);
                if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) { parameters = data; continue; }
                if (data.length == 0) continue;
                inFlight = Math.max(0, inFlight - 1);
                boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (key && !H264Rtp.hasNal(data, 7)) {
                    byte[] joined = new byte[parameters.length + data.length];
                    System.arraycopy(parameters, 0, joined, 0, parameters.length);
                    System.arraycopy(data, 0, joined, parameters.length, data.length);
                    data = joined;
                }
                return new DashLink.Frame(data, key);
            }
        }
        @Override public void requestKey() { wantKey = true; }
        @Override public void close() {
            if (codec != null) try { codec.stop(); } catch (Exception ignored) { }
            if (gpu != null) gpu.close();
            if (codec != null) codec.release();
            gpu = null;
            codec = null;
        }
    }
}
