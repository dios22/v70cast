package dev.v70cast;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import dev.v70cast.proto.DashLink;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** App-wide state: wake the dash, find a route to it, stream, and retry. Main thread only unless noted. */
final class Core {
    static final String DASH_IP = "192.168.169.1", DASH_NET = "192.168.169.";
    record Route(InetAddress local, InetAddress remote, Network network) { }

    private static Core instance;
    static Core get(Context c) { if (instance == null) instance = new Core(c.getApplicationContext()); return instance; }

    final Context context;
    final SharedPreferences prefs;
    final DashBle ble;
    final P2p p2p;
    final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);
    Runnable observer;
    String status = "Ready";
    boolean casting;
    private DashLink.Frames frames;
    private DashLink link;
    private Runnable onStopped;

    private Core(Context c) {
        context = c;
        prefs = c.getSharedPreferences("v70cast", Context.MODE_PRIVATE);
        ble = new DashBle(this);
        p2p = new P2p(this);
    }

    /** Any thread. */
    void log(String message) {
        main.post(() -> {
            lines.add(clock.format(new Date()) + "  " + message);
            while (lines.size() > 400) lines.removeFirst();
            changed();
        });
    }
    /** Any thread. */
    void status(String message) { main.post(() -> { status = message; changed(); }); }
    String logText() { return String.join("\n", lines); }
    void changed() { if (observer != null) observer.run(); }

    void start(DashLink.Frames source, Runnable stopped) {
        stop("Restarting");
        frames = source;
        onStopped = stopped;
        casting = true;
        log("Casting started on " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE);
        if (ble.paired()) { status("Waking the dash over Bluetooth…"); ble.wake(); }
        else findRoute();
    }

    void stop(String reason) {
        if (!casting) return;
        casting = false;
        if (link != null) link.stop();
        link = null;
        p2p.cancel();
        ble.stopNavigation();
        main.removeCallbacks(retry);
        status(reason);
        log(reason);
        Runnable r = onStopped;
        onStopped = null;
        frames = null;
        if (r != null) r.run();
    }

    /** Result of the Bluetooth wake. On failure we still look for the dash: the Ninebot app may have woken it. */
    void woke(boolean ok, String message) {
        if (!casting || link != null) return;
        if (!ok) log("Bluetooth wake failed, looking for the dash anyway");
        findRoute();
    }

    private final Runnable retry = this::findRoute;

    void findRoute() {
        if (!casting || link != null) return;
        Route r = wifiRoute();
        if (r != null) stream(r, "Wi-Fi"); else p2p.find();
    }

    boolean needsRoute() { return casting && link == null; }

    void p2pRoute(Route r) { if (casting && link == null) stream(r, "Wi-Fi Direct"); }

    /** The dash's own Wi-Fi, if the phone has joined it in system settings. */
    private Route wifiRoute() {
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                for (LinkAddress a : lp.getLinkAddresses()) {
                    InetAddress ip = a.getAddress();
                    if (ip instanceof Inet4Address && ip.getHostAddress().startsWith(DASH_NET))
                        return new Route(ip, InetAddress.getByName(DASH_IP), n);
                }
            }
        } catch (Exception e) { log("Wi-Fi check failed: " + e); }
        return null;
    }

    private void stream(Route r, String via) {
        log("Route via " + via + ": " + r.local().getHostAddress() + " → " + r.remote().getHostAddress());
        DashLink.Sockets sockets = port -> {
            DatagramSocket s = new DatagramSocket(null);
            try {
                if (r.network() != null) r.network().bindSocket(s);
                s.setReuseAddress(false);
                s.setSendBufferSize(256 * 1024);
                s.bind(new InetSocketAddress(r.local(), port));
                s.connect(new InetSocketAddress(r.remote(), port));
                return s;
            } catch (java.io.IOException e) { s.close(); throw e; }
        };
        DashLink session = new DashLink(sockets, frames, prefs.getInt("fps", 10), new DashLink.Listener() {
            public void log(String m) { Core.this.log(m); }
            public void status(String m) { main.post(() -> { if (casting) { status = m; changed(); } }); }
        });
        link = session;
        new Thread(() -> {
            DashLink.End end;
            try { end = session.run(); } catch (Throwable t) { log("Streaming error: " + t); end = DashLink.End.LOST; }
            DashLink.End result = end;
            main.post(() -> {
                if (link != session) return;
                link = null;
                if (result == DashLink.End.LOST && casting) {
                    status("Dash lost, reconnecting…");
                    if (ble.paired() && !ble.navigating()) ble.wake(); else main.postDelayed(retry, 2000);
                }
            });
        }, "dash-link").start();
    }

    /** The P2P link dropped while streaming. The heartbeat would notice too, but this is faster. */
    void p2pLost() {
        if (!casting || link == null) return;
        link.stop();
        link = null;
        status("Dash Wi-Fi dropped, reconnecting…");
        main.postDelayed(retry, 2000);
    }
}
