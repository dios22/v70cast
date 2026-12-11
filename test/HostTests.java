import dev.v70cast.proto.*;
import java.io.*;
import java.net.*;
import java.util.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

/** Runs on the Mac: checks the protocol against captured vectors and streams to a fake dash. */
public class HostTests {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); System.out.println("ok   " + what); }
    static byte[] b(int... v) { byte[] o = new byte[v.length]; for (int i = 0; i < v.length; i++) o[i] = (byte) v[i]; return o; }

    public static void main(String[] a) throws Exception { vectors(); h264Vectors(); link(Screen.INCH_4_3, 0); link(Screen.INCH_5, 0); link(Screen.INCH_7, 0); link(Screen.INCH_7, 0.05); wrongSize(); System.out.println("ALL PASSED"); System.exit(0); }

    static void vectors() throws Exception {
        byte[] par = new byte[16], key = new byte[16];
        for (int i = 0; i < 16; i++) { par[i] = (byte) i; key[i] = (byte) (i + 16); }
        NinebotCrypto tx = new NinebotCrypto("test"); tx.startSession(par); tx.authenticateWith(key);
        for (int i = 0; i < 4; i++) tx.encode(0x3a, 0x71, 0, b(1));
        byte[] w = tx.encode(0x3a, 0x71, 0, b(1));
        check(Arrays.equals(w, b(0x5a,0xa5,1,0x71,0xb2,0xff,0x80,0x60,0xe9,0x73,0x12,0x54,0,6)), "BLE encryption matches upstream vector");
        NinebotCrypto rx = new NinebotCrypto("test"); rx.startSession(par); rx.authenticateWith(key);
        List<byte[]> got = new ArrayList<>(); NinebotCrypto.Assembler as = new NinebotCrypto.Assembler();
        as.append(Arrays.copyOf(w, 5), got::add); as.append(Arrays.copyOfRange(w, 5, w.length), got::add);
        check(got.size() == 1 && rx.decode(got.get(0)).command == 0x71, "BLE fragments reassemble and decrypt");
        boolean stale = false; try { rx.decode(w); } catch (NinebotCrypto.StaleSerial e) { stale = true; }
        check(stale, "BLE replay rejected");
        NinebotCrypto p = new NinebotCrypto("NB-1"), q = new NinebotCrypto("NB-1");
        check(q.decode(p.encode(4, 0x5b, 0, new byte[0])).command == 0x5b, "BLE unauthenticated round trip");
        byte[] ad = b(3, 0x22, 0x11, 0x22, 0); int s = 0; for (int i = 0; i < 4; i++) s += ad[i] & 255; ad[4] = (byte) ~s;
        check(NinebotCrypto.advertisement(0x0f1f, ad) == 2 && NinebotCrypto.advertisement(0x1f0f, ad) == -1, "advertisement recognised");
        byte[] jpg = new byte[2805]; new Random(3).nextBytes(jpg); jpg[0]=-1; jpg[1]=(byte)0xd8; jpg[2803]=-1; jpg[2804]=(byte)0xd9;
        List<byte[]> ps = new ArrayList<>(); new JpegRtp(0x6d9c3fc3).sendFrame(jpg, 0xc464f246L, ps::add);
        check(ps.size() == 3 && Arrays.equals(Arrays.copyOf(ps.get(0), 20), b(0x90,0x20,0,0,0xc4,0x64,0xf2,0x46,0x6d,0x9c,0x3f,0xc3,0,0,0,1,0,1,0,0))
            && (ps.get(2)[1] & 255) == 0xa0, "RTP header matches real capture");
        check(Arrays.equals(JpegRtp.heartbeat(0), b(0x85,0xcc,0,3,0,0,0,1,'m','p','v',0,0,0,0,0)), "heartbeat matches real capture");
        check(new JpegRtp(1).bye(9, 0).length == 72, "goodbye packet size");
    }

    static void h264Vectors() {
        H264Rtp r = new H264Rtp();
        List<byte[]> ps = r.packets(new byte[3000], 0x1234567, true);
        check(ps.size() == 3 && Arrays.equals(Arrays.copyOf(ps.get(0), 20), b(0x90,0x20,0,0,1,0x23,0x45,0x67,0,0,0,0,0,0,0,1,0,0x11,0x67,0x05))
            && (ps.get(2)[1] & 255) == 0xa0 && ps.get(2)[17] == 9 && ps.get(1)[17] == 1 && ps.get(2)[3] == 2, "H.264 packet headers");
        check(r.packets(new byte[10], 0, false).get(0)[17] == 0x1a, "H.264 single-packet delta frame");
        check(Arrays.equals(H264Rtp.heartbeat(1), b(0x85,0xcc,0,4,0,0,0,0,0,0,0,0,1,0,0,0,2,0,0,0)), "5/7-inch heartbeat matches capture");
        List<byte[]> out = new ArrayList<>();
        Kcp k = new Kcp(3, (d, n) -> out.add(d)); k.setNodelay(1, 10, 2, true); k.setMtu(1400); k.send(b(0x11, 0x22)); k.update(0);
        byte[] p = out.get(0);
        check(p[0] == 3 && (p[4] & 255) == 81 && p[20] == 2 && p[24] == 0x11, "KCP header matches 7-inch capture");
        check(H264Rtp.hasNal(b(0,0,0,1,0x67,1), 7) && !H264Rtp.hasNal(b(0,0,0,1,0x41,1), 7), "key frame parameters found");
        check(Screen.named("junk") == Screen.INCH_4_3 && Screen.named("INCH_7") == Screen.INCH_7, "screen size is remembered");
    }

    /** Pictures whose content can be checked on arrival: JPEGs for 4.3", numbered random bytes otherwise. */
    static class Source implements DashLink.Frames {
        final Screen screen; final ArrayDeque<DashLink.Frame> ready = new ArrayDeque<>(); int n; boolean key = true; volatile boolean closed;
        Source(Screen s) { screen = s; }
        public void capture() {
            if (screen.jpeg()) try { BufferedImage im = new BufferedImage(480, 272, BufferedImage.TYPE_INT_RGB);
                Random r = new Random(n++); for (int x = 0; x < 480; x++) for (int y = 0; y < 272; y++) im.setRGB(x, y, r.nextInt(64) | x << 8);
                ByteArrayOutputStream o = new ByteArrayOutputStream(); ImageIO.write(im, "jpg", o); ready.add(new DashLink.Frame(o.toByteArray(), true)); } catch (IOException e) { }
            else { ready.add(new DashLink.Frame(body(n, key), key)); n++; key = n % 12 == 0; }
        }
        static byte[] body(int n, boolean key) { byte[] d = new byte[key ? 24000 : 6000]; new Random(n).nextBytes(d); d[0] = (byte) (n >> 8); d[1] = (byte) n; return d; }
        public DashLink.Frame poll() { return ready.poll(); }
        public void requestKey() { key = true; }
        public void close() { closed = true; }
    }

    /** Fake dash: ignores us for 1.5 s, echoes heartbeats, rebuilds and checks pictures, then goes silent. `loss` drops packets both ways. */
    static void link(Screen screen, double loss) throws Exception {
        System.out.println("---- " + screen.title + (loss > 0 ? ", with " + Math.round(loss * 100) + "% packet loss" : ""));
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        DatagramSocket dv = new DatagramSocket(0, lo), dc = new DatagramSocket(0, lo);
        dv.setReceiveBufferSize(1 << 20);
        int[] good = {0}, conv = {7}; boolean[] silent = {false}, bye = {false}; List<String> bad = Collections.synchronizedList(new ArrayList<>());
        long t0 = System.currentTimeMillis();
        Random drop = new Random(5);
        Thread.ofPlatform().daemon().start(() -> { try { byte[] buf = new byte[2048]; while (true) {
            DatagramPacket d = new DatagramPacket(buf, buf.length); dc.receive(d);
            if ((buf[1] & 255) == 200 || (buf[1] & 255) == 203) { bye[0] = true; continue; }
            if (silent[0] || System.currentTimeMillis() - t0 < 1500) continue;
            byte[] r = b(0x85,0xcc,0,4,0,0,0,1,0,0,0,0,buf[12],buf[13],buf[14],buf[15],2,0,0,0);
            if (screen.kcp()) { r = Arrays.copyOf(r, 24); r[3] = 5; r[20] = (byte) conv[0]; }
            dc.send(new DatagramPacket(r, r.length, d.getSocketAddress())); } } catch (IOException e) { } });
        Thread.ofPlatform().daemon().start(() -> { try { byte[] buf = new byte[2048]; ByteArrayOutputStream f = new ByteArrayOutputStream(); int[] seq = {-1};
            SocketAddress[] peer = new SocketAddress[1]; Kcp[] kcp = new Kcp[1];
            java.util.function.Consumer<byte[]> rtp = p -> { try {
                int q = (p[2] & 255) << 8 | p[3] & 255; if (seq[0] >= 0 && q != ((seq[0] + 1) & 0xffff) && q != 0) bad.add("sequence gap"); seq[0] = q;
                f.write(p, 20, p.length - 20);
                if ((p[1] & 0x80) == 0) return;
                byte[] all = f.toByteArray(); f.reset();
                boolean ok;
                if (screen.jpeg()) { BufferedImage im = ImageIO.read(new ByteArrayInputStream(all)); ok = im != null && im.getWidth() == 480 && im.getHeight() == 272; }
                else { boolean key = (p[17] & 3) == 1; ok = same(all, key); }
                if (ok) good[0]++; else bad.add("bad picture");
            } catch (IOException e) { bad.add(e.toString()); } };
            dv.setSoTimeout(5);
            while (true) { DatagramPacket d = new DatagramPacket(buf, buf.length);
                try { dv.receive(d); } catch (SocketTimeoutException e) { if (kcp[0] != null) kcp[0].update(System.currentTimeMillis() - t0); continue; }
                peer[0] = d.getSocketAddress();
                byte[] p = Arrays.copyOf(buf, d.getLength());
                if (drop.nextDouble() < loss) continue;
                if (!screen.kcp()) { rtp.accept(p); continue; }
                if (silent[0]) continue;
                if (kcp[0] == null) { kcp[0] = new Kcp(p[0], (o, n) -> { if (drop.nextDouble() >= loss) dv.send(new DatagramPacket(o, n, peer[0])); }); kcp[0].setNodelay(1, 10, 2, true); kcp[0].setMtu(1400); kcp[0].setWndSize(256, 256); }
                kcp[0].input(p); kcp[0].update(System.currentTimeMillis() - t0);
                for (byte[] m; (m = kcp[0].recv()) != null; ) rtp.accept(m); } } catch (IOException e) { } });
        DashLink.Sockets sk = port -> { DatagramSocket s = new DatagramSocket(0, lo); s.connect(lo, port == 5012 ? dv.getLocalPort() : dc.getLocalPort()); return s; };
        DashLink.Listener ls = new DashLink.Listener() { public void log(String m) { System.out.println("     log: " + m); } public void status(String m) { System.out.println("     status: " + m); } };
        Source src = new Source(screen);
        DashLink one = new DashLink(sk, src, screen, screen.fps, ls); DashLink.End[] end = new DashLink.End[1];
        Thread t = new Thread(() -> end[0] = one.run()); t.start();
        Thread.sleep(1200); check(screen == Screen.INCH_5 ? good[0] > 10 : good[0] == 0, "before the dash answers: " + (screen == Screen.INCH_5 ? "video already flowing" : "no video"));
        Thread.sleep(1300); int from = good[0]; Thread.sleep(3000); int rate = (good[0] - from) / 3;
        check(rate >= screen.fps * 0.8 && rate <= screen.fps * 1.2, "intact pictures at " + rate + " fps (target " + screen.fps + ")");
        silent[0] = true; t.join(7000); check(end[0] == DashLink.End.LOST && src.closed, "lost dash detected, encoder released");
        silent[0] = false; conv[0] = 7; DashLink two = new DashLink(sk, new Source(screen), screen, screen.fps, ls); Thread u = new Thread(() -> end[0] = two.run()); bye[0] = false; u.start();
        Thread.sleep(1500); two.stop(); u.join(1000); Thread.sleep(100);
        check(end[0] == DashLink.End.STOPPED && bye[0], "stop sends goodbye");
        if (screen.kcp()) bad.removeIf(x -> x.equals("sequence gap")); // the new session restarts numbering
        check(bad.isEmpty(), "no corrupt pictures " + bad);
        dv.close(); dc.close();
    }
    /** Frame numbers wrap at 65536; the body is otherwise fully determined by its number. */
    static boolean same(byte[] all, boolean key) { return Arrays.equals(all, Source.body((all[0] & 255) << 8 | all[1] & 255, key)); }

    /** Choosing the wrong size must explain itself rather than just hang. */
    static void wrongSize() throws Exception {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        DatagramSocket dash = new DatagramSocket(0, lo);
        Thread.ofPlatform().daemon().start(() -> { try { byte[] buf = new byte[2048]; while (true) { DatagramPacket d = new DatagramPacket(buf, buf.length); dash.receive(d);
            if (d.getLength() != 20) continue; byte[] r = Arrays.copyOf(buf, 24); r[3] = 5; r[7] = 1; r[20] = 7; dash.send(new DatagramPacket(r, 24, d.getSocketAddress())); } } catch (IOException e) { } });
        String[] seen = {""};
        DashLink l = new DashLink(p -> { DatagramSocket s = new DatagramSocket(0, lo); s.connect(lo, dash.getLocalPort()); return s; }, new Source(Screen.INCH_5), Screen.INCH_5, 30,
            new DashLink.Listener() { public void log(String m) { seen[0] += m; } public void status(String m) { } });
        Thread t = new Thread(l::run); t.start(); Thread.sleep(800); l.stop(); t.join();
        check(seen[0].contains("7-inch"), "wrong size gives a hint");
    }
}
