package dev.v70cast.proto;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;

/** One streaming session to the dash. Plain Java so it can be tested off the phone. */
public final class DashLink {
    public enum End { STOPPED, LOST }
    public interface Sockets { DatagramSocket open(int port) throws IOException; }
    public interface Frames { /** A newly encoded JPEG, or null if the picture has not changed. */ byte[] next(); }
    public interface Listener { void log(String message); void status(String message); }

    private static final long KEEPALIVE_MS = 500;
    private final Sockets sockets;
    private final Frames frames;
    private final Listener listener;
    private final int fps;
    private volatile boolean stopped;

    public DashLink(Sockets sockets, Frames frames, int fps, Listener listener) {
        this.sockets = sockets; this.frames = frames; this.fps = fps; this.listener = listener;
    }

    public void stop() { stopped = true; }

    public End run() {
        DatagramSocket[] s = openBoth();
        if (s == null) return End.STOPPED;
        try { return stream(s[0], s[1]); }
        finally { s[0].close(); s[1].close(); }
    }

    private DatagramSocket[] openBoth() {
        String previous = null;
        while (!stopped) {
            DatagramSocket video = null;
            try {
                video = sockets.open(JpegRtp.VIDEO_PORT);
                return new DatagramSocket[]{video, sockets.open(JpegRtp.CONTROL_PORT)};
            } catch (IOException e) {
                if (video != null) video.close();
                String text = e instanceof BindException && String.valueOf(e.getMessage()).contains("EADDRINUSE")
                        ? "Another app (probably Ninebot's own casting) is using the dash port. Close it." : "Waiting for the dash network: " + e.getMessage();
                if (!text.equals(previous)) { listener.log(text); listener.status(text); previous = text; }
                sleep(500);
            }
        }
        return null;
    }

    private End stream(DatagramSocket video, DatagramSocket control) {
        SecureRandom random = new SecureRandom();
        JpegRtp rtp = new JpegRtp(random.nextInt());
        Heartbeat beat = new Heartbeat();
        long began = now(), base = random.nextInt() & 0xffffffffL, timestamp = base;
        long nextBeat = began, nextFrame = began, lastSent = -1, nextStats = began + 1000, statsAt = began;
        int counter = 0, sent = 0, statsSent = 0;
        long errors = 0;
        byte[] jpeg = null;
        byte[] buffer = new byte[2048];
        listener.status("Waiting for the dash to answer…");
        while (!stopped) {
            long t = now();
            if (t >= nextBeat) {
                byte[] probe = JpegRtp.heartbeat(counter);
                try { control.send(new DatagramPacket(probe, probe.length)); beat.sent(counter, t); }
                catch (IOException e) { if (errors++ == 0) listener.log("Heartbeat send failed: " + e.getMessage()); }
                counter = (counter + 1) & 0x7fffffff;
                nextBeat = t + 1000;
            }
            try { // the 5 ms receive timeout also paces this loop
                control.setSoTimeout(5);
                DatagramPacket in = new DatagramPacket(buffer, buffer.length);
                control.receive(in);
                boolean first = beat.state(now()) == Heartbeat.State.WAITING;
                long trip = beat.received(JpegRtp.heartbeatReply(buffer, in.getLength()), now());
                if (trip >= 0 && first) listener.log("Dash answered in " + trip + " ms");
                else if (trip < 0 && first) listener.log("Unrecognised dash packet: " + hex(buffer, in.getLength()));
            } catch (SocketTimeoutException idle) {
                // nothing waiting
            } catch (IOException e) { // e.g. port unreachable while the dash is still starting its receiver
                if (errors++ == 0) listener.log("Dash not receiving yet: " + e.getMessage());
                sleep(20);
            }
            t = now();
            Heartbeat.State state = beat.state(t);
            if (state == Heartbeat.State.LOST) { listener.log("Dash stopped answering after " + sent + " frames"); return End.LOST; }
            if (state == Heartbeat.State.READY && t >= nextFrame) {
                byte[] fresh = frames.next();
                if (fresh != null) jpeg = fresh;
                if (jpeg != null && (fresh != null || t - lastSent >= KEEPALIVE_MS)) {
                    timestamp = (base + t - began) & 0xffffffffL;
                    try {
                        rtp.sendFrame(jpeg, timestamp, p -> video.send(new DatagramPacket(p, p.length)));
                        sent++;
                    } catch (IOException e) { if (errors++ == 0) listener.log("Video send failed: " + e.getMessage()); }
                    lastSent = t;
                    nextFrame = t + 1000 / fps;
                }
            }
            if (t >= nextStats) {
                if (state == Heartbeat.State.READY) listener.status(jpeg == null ? "Dash connected, waiting for a picture…"
                        : "Casting · " + Math.round((sent - statsSent) * 1000.0 / (t - statsAt)) + " fps");
                statsSent = sent; statsAt = t; nextStats = t + 1000;
            }
        }
        if (beat.state(now()) == Heartbeat.State.READY) {
            byte[] bye = rtp.bye(timestamp, System.currentTimeMillis());
            try { control.send(new DatagramPacket(bye, bye.length)); } catch (IOException ignored) { }
        }
        listener.log("Stopped after " + sent + " frames");
        return End.STOPPED;
    }

    private static long now() { return System.nanoTime() / 1_000_000; }
    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    public static String hex(byte[] b, int len) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(len, 48); i++) s.append(String.format("%02x", b[i] & 255));
        return s.toString();
    }
}
