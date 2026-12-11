package dev.v70cast;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.SystemClock;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Finds and joins the dash's Wi-Fi Direct group. Main thread only. */
@SuppressLint("MissingPermission")
final class P2p {
    private final Core core;
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;
    List<WifiP2pDevice> peers = new ArrayList<>();
    private boolean finding, connecting, joined;
    private String seen = "";
    private long scanUntil;

    P2p(Core core) {
        this.core = core;
        manager = (WifiP2pManager) core.context.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = manager == null ? null : manager.initialize(core.context, core.main.getLooper(), () -> core.log("Wi-Fi Direct service closed, restart the app"));
        IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(i.getAction())) refreshPeers();
                else checkGroup();
            }
        };
        if (Build.VERSION.SDK_INT >= 33) core.context.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
        else core.context.registerReceiver(r, f);
    }

    static boolean looksNinebot(String name) {
        return name != null && name.matches("(?i)DIRECT-9c4h[A-Z0-9]{4,16}|(DIRECT-)?c7[A-Z0-9]+|DIRECT-082g[A-Z0-9]{8}|.*ninebot.*");
    }

    /** 7-inch dashes use a name many other devices could have, so those are suggested but never joined unasked. */
    boolean maybeDash(String name) {
        return looksNinebot(name) || core.screen().kcp() && name != null && name.matches("DIRECT-[A-Za-z0-9]{8}");
    }

    private String savedKey() { return "dash_" + core.screen().name(); }

    private boolean ready() {
        String p = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        if (channel == null) { core.status("This phone has no Wi-Fi Direct"); return false; }
        if (core.context.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) { core.status("Allow the nearby-devices permission first"); return false; }
        return true;
    }

    /** Scan; when casting, also join the dash automatically once it is recognised. */
    void find() {
        if (!ready()) return;
        finding = true;
        scanUntil = SystemClock.elapsedRealtime() + 55_000;
        core.status("Looking for the dash's Wi-Fi…");
        checkGroup();
        core.main.removeCallbacks(rescan);
        rescan.run();
    }

    void cancel() {
        finding = false;
        core.main.removeCallbacks(rescan);
        core.main.removeCallbacks(connectTimeout);
        if (channel == null) return;
        if (connecting) manager.cancelConnect(channel, null);
        if (joined) manager.removeGroup(channel, null);
        connecting = joined = false;
    }

    private final Runnable rescan = new Runnable() {
        @Override public void run() {
            if (!finding || joined) return;
            if (!core.casting && SystemClock.elapsedRealtime() > scanUntil) { finding = false; core.status(peers.isEmpty() ? "No dash found" : "Tap your dash in the list below"); return; }
            if (!connecting) manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                public void onSuccess() { refreshPeers(); }
                public void onFailure(int reason) { core.log("Wi-Fi scan failed (" + reason + "). Check that Wi-Fi" + (Build.VERSION.SDK_INT < 33 ? " and Location are" : " is") + " on."); }
            });
            core.main.postDelayed(this, 15_000);
        }
    };

    private void refreshPeers() {
        if (channel == null || !ready()) return;
        manager.requestPeers(channel, list -> {
            peers = new ArrayList<>(list.getDeviceList());
            peers.sort((a, b) -> Boolean.compare(!maybeDash(a.deviceName), !maybeDash(b.deviceName)));
            StringBuilder names = new StringBuilder();
            for (WifiP2pDevice d : peers) names.append(d.deviceName).append("  ");
            if (!names.toString().equals(seen)) { seen = names.toString(); core.log("Wi-Fi Direct devices: " + (seen.isEmpty() ? "none" : seen)); }
            core.changed();
            if (!core.casting || !finding || connecting || joined) return;
            String saved = core.prefs.getString(savedKey(), "");
            WifiP2pDevice pick = null;
            int candidates = 0;
            for (WifiP2pDevice d : peers) {
                if (!saved.isEmpty() && saved.equals(d.deviceName)) { pick = d; candidates = 1; break; }
                if (looksNinebot(d.deviceName)) { pick = d; candidates++; }
            }
            if (candidates == 1) connect(pick);
            else if (!peers.isEmpty()) core.status("Tap your dash in the list below");
        });
    }

    void connect(WifiP2pDevice d) {
        if (!ready() || connecting) return;
        connecting = true;
        core.prefs.edit().putString(savedKey(), d.deviceName).apply();
        core.status("Connecting to " + d.deviceName + "…");
        core.log("Connecting to " + d.deviceName);
        WifiP2pConfig c = new WifiP2pConfig();
        c.deviceAddress = d.deviceAddress;
        c.wps.setup = WpsInfo.PBC;
        c.groupOwnerIntent = 0; // the dash hosts the group
        core.main.postDelayed(connectTimeout, 30_000);
        manager.connect(channel, c, new WifiP2pManager.ActionListener() {
            public void onSuccess() { core.log("Connection requested, accept any prompt on the dash"); }
            public void onFailure(int reason) { failed("Connection refused (" + reason + ")"); }
        });
    }

    private final Runnable connectTimeout = this::timedOut;

    private void timedOut() {
        if (!connecting) return;
        manager.cancelConnect(channel, null);
        failed("Connecting to the dash timed out");
    }

    private void failed(String message) {
        connecting = false;
        core.main.removeCallbacks(connectTimeout);
        core.log(message);
        core.status(message);
    }

    private void checkGroup() {
        if (channel == null || !ready()) return;
        manager.requestConnectionInfo(channel, info -> {
            if (info == null || !info.groupFormed) {
                if (joined) { joined = false; core.log("Wi-Fi Direct disconnected"); core.p2pLost(); }
                return;
            }
            if (joined && !core.needsRoute()) return;
            manager.requestGroupInfo(channel, group -> {
                if (group == null || info.groupOwnerAddress == null) { if (finding || connecting) core.main.postDelayed(this::checkGroup, 700); return; }
                String owner = group.getOwner() == null ? "" : String.valueOf(group.getOwner().deviceName);
                String remote = info.groupOwnerAddress.getHostAddress();
                boolean ours = remote.equals(core.screen().ip) || looksNinebot(owner) || looksNinebot(group.getNetworkName())
                        || (connecting && owner.equals(core.prefs.getString(savedKey(), "")));
                if (!ours) { core.log("Ignoring a Wi-Fi Direct link to " + owner + " (" + remote + ")"); return; }
                if (info.isGroupOwner) { failed("The phone became the Wi-Fi host instead of the dash. Try again."); manager.removeGroup(channel, null); return; }
                Inet4Address local = null;
                try {
                    NetworkInterface ni = NetworkInterface.getByName(group.getInterface());
                    if (ni != null) for (InetAddress a : Collections.list(ni.getInetAddresses())) if (a instanceof Inet4Address v4) local = v4;
                } catch (Exception e) { core.log("Interface check: " + e); }
                if (local == null) { if (finding || connecting) core.main.postDelayed(this::checkGroup, 500); return; }
                connecting = false;
                joined = true;
                core.main.removeCallbacks(connectTimeout);
                core.status("Joined the dash's Wi-Fi");
                core.log("Joined " + group.getNetworkName() + " on " + group.getInterface());
                core.p2pRoute(new Core.Route(local, info.groupOwnerAddress, null));
            });
        });
    }
}
