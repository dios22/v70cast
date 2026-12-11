package dev.v70cast;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.wifi.p2p.WifiP2pDevice;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.v70cast.proto.Screen;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private Core core;
    private RadioGroup sizes;
    private CheckBox fast;
    private TextView status, bleStatus, log;
    private Button cast, test, scan, forget;
    private LinearLayout peers, scooters;
    private String shown = "";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        core = Core.get(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        page.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);

        status = text(page, "", 22, true);

        heading(page, "Dash screen size");
        sizes = new RadioGroup(this);
        for (Screen s : Screen.values()) {
            RadioButton r = new RadioButton(this);
            r.setId(s.ordinal() + 1);
            r.setText(s.title);
            sizes.addView(r);
        }
        sizes.check(core.screen().ordinal() + 1);
        sizes.setOnCheckedChangeListener((g, id) -> {
            core.prefs.edit().putString("screen", Screen.values()[id - 1].name()).apply();
            shown = ""; // which Wi-Fi names look like a dash depends on the size
            refresh();
        });
        page.addView(sizes);
        cast = button(page, "Cast my screen", v -> { if (core.casting) core.stop("Stopped"); else begin(true); });
        test = button(page, "Send test pattern", v -> begin(false));

        heading(page, "Dash Wi-Fi");
        text(page, "Your dash usually appears only while it is in navigation casting mode.", 14, false);
        button(page, "Find my dash", v -> { if (allowed()) core.p2p.find(); });
        peers = list(page);

        heading(page, "Automatic wake-up (optional)");
        text(page, "Opens navigation mode on the dash over Bluetooth, so you don't need the Ninebot app.", 14, false);
        bleStatus = text(page, "", 16, true);
        scan = button(page, "", v -> { if (core.ble.busy()) core.ble.cancel(); else if (allowed()) core.ble.scan(); });
        scooters = list(page);
        forget = button(page, "Forget this scooter", v -> core.ble.forget());

        heading(page, "Picture (applies at the next start)");
        option(page, "Turn the phone screen sideways", "landscape", true);
        option(page, "Fill the dash (crops the edges)", "fill", false);
        option(page, "Dim the phone while casting", "dim", false);
        fast = new CheckBox(this);
        fast.setText("15 fps instead of 10 (4.3 inch only, untested on the dash)");
        fast.setChecked(core.prefs.getInt("fps", 10) > 10);
        fast.setOnCheckedChangeListener((v, on) -> core.prefs.edit().putInt("fps", on ? 15 : 10).apply());
        page.addView(fast);

        heading(page, "Log");
        button(page, "Share log", v -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, core.logText()), "Share log")));
        log = text(page, "", 12, false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        allowed();
    }

    @Override protected void onStart() { super.onStart(); core.observer = this::refresh; refresh(); }
    @Override protected void onStop() { core.observer = null; super.onStop(); }

    private void refresh() {
        status.setText(core.status);
        cast.setText(core.casting ? "Stop casting" : "Cast my screen");
        for (int i = 0; i < sizes.getChildCount(); i++) sizes.getChildAt(i).setEnabled(!core.casting);
        fast.setEnabled(core.screen().jpeg());
        test.setVisibility(core.casting ? View.GONE : View.VISIBLE);
        DashBle ble = core.ble;
        bleStatus.setText(ble.pressP ? "PRESS P ON THE SCOOTER NOW" : !ble.status.isEmpty() ? ble.status : ble.paired() ? "Paired with " + ble.pairedName() : "Not paired");
        scan.setText(ble.busy() ? "Cancel" : ble.paired() ? "Pair again" : "Find my scooter");
        scan.setVisibility(core.casting ? View.GONE : View.VISIBLE);
        forget.setVisibility(ble.paired() && !ble.busy() ? View.VISIBLE : View.GONE);
        log.setText(core.logText());

        StringBuilder now = new StringBuilder(); // rebuild the lists only when they change, so taps are not lost
        for (WifiP2pDevice d : core.p2p.peers) now.append(d.deviceName).append(d.deviceAddress).append(d.status);
        now.append('|');
        for (DashBle.Vehicle v : ble.found.values()) now.append(v.address());
        if (now.toString().equals(shown)) return;
        shown = now.toString();
        peers.removeAllViews();
        for (WifiP2pDevice d : core.p2p.peers)
            button(peers, d.deviceName + (core.p2p.maybeDash(d.deviceName) ? "  (may be your dash)" : ""), v -> core.p2p.connect(d));
        scooters.removeAllViews();
        for (DashBle.Vehicle v : ble.found.values()) if (v.address() != null) button(scooters, "Pair with " + v.name(), x -> confirmPair(v));
    }

    private void confirmPair(DashBle.Vehicle v) {
        new AlertDialog.Builder(this).setTitle("Pair with " + v.name() + "?")
                .setMessage("Only pair your own scooter, parked.\n\nPairing writes a new Bluetooth key to the scooter. The Ninebot app may then need to be paired again, "
                        + "and phone unlocking may stop until you do. Have your physical key or NFC card with you.\n\nWait until the app tells you to press P.")
                .setPositiveButton("Pair", (d, w) -> core.ble.pair(v)).setNegativeButton("Cancel", null).show();
    }

    private void begin(boolean screen) {
        if (!allowed()) return;
        if (!screen) { startForegroundService(new Intent(this, CastService.class)); return; }
        if (!Settings.canDrawOverlays(this) && !core.prefs.getBoolean("asked_overlay", false)) {
            core.prefs.edit().putBoolean("asked_overlay", true).apply();
            new AlertDialog.Builder(this).setTitle("Keep the screen on?")
                    .setMessage("Casting stops if the phone locks. Allow \"Appear on top\" so V70 Cast can keep the screen on and turn it sideways, then press Cast again.")
                    .setPositiveButton("Open settings", (d, w) -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("Skip", (d, w) -> begin(true)).show();
            return;
        }
        startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1 && result == RESULT_OK && data != null)
            startForegroundService(new Intent(this, CastService.class).putExtra(CastService.DATA, data));
    }

    private boolean allowed() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) { need.add(Manifest.permission.NEARBY_WIFI_DEVICES); }
        else { need.add(Manifest.permission.ACCESS_FINE_LOCATION); need.add(Manifest.permission.ACCESS_COARSE_LOCATION); }
        if (Build.VERSION.SDK_INT >= 31) { need.add(Manifest.permission.BLUETOOTH_SCAN); need.add(Manifest.permission.BLUETOOTH_CONNECT); }
        need.removeIf(p -> checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED);
        if (need.isEmpty()) return true;
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(need.toArray(new String[0]), 2);
        return false;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void heading(LinearLayout p, String s) { text(p, s, 18, true).setPadding(0, dp(28), 0, dp(4)); }
    private TextView text(LinearLayout p, String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        p.addView(t);
        return t;
    }
    private Button button(LinearLayout p, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        p.addView(b);
        return b;
    }
    private LinearLayout list(LinearLayout p) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        p.addView(l);
        return l;
    }
    private void option(LinearLayout p, String s, String key, boolean def) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setChecked(core.prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener((v, on) -> core.prefs.edit().putBoolean(key, on).apply());
        p.addView(c);
    }
}
