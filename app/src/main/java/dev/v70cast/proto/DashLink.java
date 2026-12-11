package dev.v70cast.proto;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

/** One streaming session to the dash. Plain Java so it can be tested off the phone. */
public final class DashLink {
    public enum End { STOPPED, LOST }
    public interface Sockets { DatagramSocket open(int port) throws IOException; }
    public record Frame(byte[] data, boolean key) { }
    /** Encoded pictures. Every call is made on the streaming thread. */
    public interface Frames {
        /** Called at the frame rate: take a new picture if there is one, or repeat the last one now and then. */
        void capture();
        /** The next encoded frame that is ready, or null. */
        Frame poll();
        /** Ask for a picture that can be decoded without earlier ones. */
        void requestKey();
        void close();
    }
    public interface Listener { void log(String message); void status(String message); }

    private static final long NO_ACK_MS = 8_000;
    private static final int KCP_BUSY = 64, KCP_FULL = 256;
    private final Sockets sockets;
    private final Frames frames;
    private final Listener listener;
    private final Screen screen;
    private final int fps;
    private long errors;
    private volatile boolean stopped;

    public DashLink(Sockets sockets, Frames frames, Screen screen, int fps, Listener listener) {
        this.screen = screen;
        this.sockets = sockets; this.frames = frames; this.fps = fps; this.listener = listener;
    }

    public void stop() { stopped = true; }

    public End run() {
        DatagramSocket[] s = null;
        try {
            s = openBoth();
            return s == null ? End.STOPPED : stream(s[0], s[1]);
        } finally {
            if (s != null) { s[0].close(); s[1].close(); }
            frames.close();
        }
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
        JpegRtp jpegRtp = new JpegRtp(random.nextInt());
        H264Rtp h264Rtp = new H264Rtp();
        Heartbeat beat = new Heartbeat();
        long began = now(), base = screen.jpeg() ? random.nextInt() & 0xffffffffL : 0, timestamp = base;
        long nextBeat = began, nextFrame = began, nextStats = began + 1000, statsAt = began, ackedAt = began;
        int counter = 0, sent = 0, statsSent = 0, interval = 1000 / fps;
        boolean needKey = !screen.jpeg(), hinted = false, acked = false;
        Kcp kcp = null;
        byte[] buffer = new byte[2048];
        JpegRtp.Sink udp = p -> video.send(new DatagramPacket(p, p.length));
        listener.status("Waiting for the dash to answer…");
        while (!stopped) {
            long t = now();
            if (t >= nextBeat) {
                byte[] probe = screen.jpeg() ? JpegRtp.heartbeat(counter) : H264Rtp.heartbeat(counter);
                try { control.send(new DatagramPacket(probe, probe.length)); beat.sent(counter, t); }
                catch (IOException e) { failed("Heartbeat send", e); }
                counter = (counter + 1) & 0x7fffffff;
                nextBeat = t + 1000;
            }
            try { // the receive timeout also paces this loop
                control.setSoTimeout(screen.jpeg() ? 5 : 2);
                DatagramPacket in = new DatagramPacket(buffer, buffer.length);
                control.receive(in);
                int len = in.getLength(), id = JpegRtp.heartbeatReply(buffer, len);
                boolean first = beat.state(now()) == Heartbeat.State.WAITING;
                if (id >= 0 && !screen.jpeg() && (len == 24) != screen.kcp()) {
                    if (!hinted) {
                        String hint = "This looks like a " + (len == 24 ? "7" : "4.3 or 5") + "-inch dash. Stop and choose that size.";
                        listener.log(hint);
                        listener.status(hint);
                        hinted = true;
                    }
                } else {
                    long trip = beat.received(id, now());
                    if (trip >= 0) {
                        if (first) { listener.log("Dash answered in " + trip + " ms"); frames.requestKey(); }
                        if (screen.kcp() && (kcp == null || kcp.getConv() != H264Rtp.conversation(buffer))) {
                            kcp = openKcp(H264Rtp.conversation(buffer), udp);
                            ackedAt = now();
                            needKey = true;
                            frames.requestKey();
                        }
                    } else if (first) listener.log("Unrecognised dash packet: " + hex(buffer, len));
                }
            } catch (SocketTimeoutException idle) {
                // nothing waiting
            } catch (IOException e) { // e.g. port unreachable while the dash is still starting its receiver
                failed("Dash receive", e);
                sleep(20);
            }
            if (kcp != null) {
                int before = kcp.waitSnd();
                readAcks(video, kcp, buffer);
                int after = kcp.waitSnd();
                if (after < before && !acked) { acked = true; listener.log("Dash confirmed receiving video"); }
                if (after < before || after == 0) ackedAt = now();
                kcp.update(now());
                if (kcp.getState() < 0 || now() - ackedAt > NO_ACK_MS) { listener.log("Dash stopped confirming video after " + sent + " frames"); return End.LOST; }
            }
            t = now();
            Heartbeat.State state = beat.state(t);
            if (state == Heartbeat.State.LOST) { listener.log("Dash stopped answering after " + sent + " frames"); return End.LOST; }
            // The 5-inch dash is sent video straight away; the others only once they answer.
            boolean open = screen.kcp() ? kcp != null && kcp.waitSnd() < KCP_BUSY
                    : state == Heartbeat.State.READY || screen == Screen.INCH_5;
            if (open && t >= nextFrame) {
                frames.capture();
                nextFrame = Math.max(nextFrame + interval, t + interval / 2);
            }
            for (Frame f; (f = frames.poll()) != null; ) {
                if (needKey && !f.key()) { frames.requestKey(); continue; }
                timestamp = (base + t - began) & 0xffffffffL;
                try {
                    if (screen.jpeg()) jpegRtp.sendFrame(f.data(), timestamp, udp);
                    else {
                        List<byte[]> packets = h264Rtp.packets(f.data(), timestamp, f.key());
                        if (screen.kcp()) {
                            // each packet becomes two KCP segments
                            if (kcp == null || kcp.waitSnd() + packets.size() * 2 > KCP_FULL) { needKey = true; frames.requestKey(); continue; }
                            for (byte[] p : packets) kcp.send(p);
                            kcp.update(now());
                        } else for (int i = 0; i < packets.size(); i++) {
                            udp.send(packets.get(i));
                            if (packets.size() > 12 && i % 8 == 7) LockSupport.parkNanos(750_000); // don't flood the dash
                        }
                    }
                    sent++;
                    needKey = false;
                } catch (IOException e) {
                    failed("Video send", e);
                    needKey = !screen.jpeg();
                    if (needKey) frames.requestKey();
                }
            }
            if (t >= nextStats) {
                if (state == Heartbeat.State.READY) listener.status(sent == 0 ? "Dash connected, waiting for a picture…"
                        : "Casting · " + Math.round((sent - statsSent) * 1000.0 / (t - statsAt)) + " fps");
                statsSent = sent; statsAt = t; nextStats = t + 1000;
            }
        }
        if (beat.state(now()) == Heartbeat.State.READY) {
            byte[] bye = screen.jpeg() ? jpegRtp.bye(timestamp, System.currentTimeMillis()) : H264Rtp.bye();
            try { control.send(new DatagramPacket(bye, bye.length)); } catch (IOException ignored) { }
        }
        listener.log("Stopped after " + sent + " frames");
        return End.STOPPED;
    }

    private Kcp openKcp(long conversation, JpegRtp.Sink udp) {
        Kcp kcp = new Kcp(conversation, (data, size) -> {
            try { udp.send(data); } catch (IOException e) { failed("Video send", e); } // KCP sends it again
        });
        kcp.setNodelay(1, 10, 2, true);
        kcp.setMtu(1400);
        kcp.setWndSize(256, 256);
        listener.log("7-inch video connection " + conversation);
        return kcp;
    }

    private void readAcks(DatagramSocket video, Kcp kcp, byte[] buffer) {
        try {
            video.setSoTimeout(1);
            for (int i = 0; i < 32; i++) {
                DatagramPacket in = new DatagramPacket(buffer, buffer.length);
                video.receive(in);
                kcp.input(Arrays.copyOf(buffer, in.getLength()));
            }
        } catch (SocketTimeoutException idle) {
            // nothing waiting
        } catch (IOException e) { failed("Video receive", e); }
    }

    private void failed(String what, IOException e) { if (errors++ == 0) listener.log(what + " failed: " + e.getMessage()); }

    private static long now() { return System.nanoTime() / 1_000_000; }
    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    public static String hex(byte[] b, int len) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(len, 48); i++) s.append(String.format("%02x", b[i] & 255));
        return s.toString();
    }
}
