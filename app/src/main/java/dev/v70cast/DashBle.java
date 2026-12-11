// Ported from CarWithin's NinebotVehicleBle.kt (https://github.com/xmz28/CarWithin), AGPL-3.0.
package dev.v70cast;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import dev.v70cast.proto.DashLink;
import dev.v70cast.proto.NinebotCrypto;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Optional: pairs with the scooter once, then switches its dash to navigation mode. Main thread only. */
@SuppressLint("MissingPermission")
final class DashBle {
    record Vehicle(String address, String name, int serialLength) { }
    private enum Phase { IDLE, SCAN, CONNECT, MTU, DISCOVER, PREPARE, PAIR, AUTH, START, ACTIVE, STOP }
    private static final UUID SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
            WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
            NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
            CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String ALIAS = "v70cast.vehicle";

    private final Core core;
    final Map<String, Vehicle> found = new LinkedHashMap<>();
    String status = "";
    boolean pressP;
    private Phase phase = Phase.IDLE;
    private ScanCallback scan;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic write;
    private Vehicle vehicle;
    private boolean pairing, sending;
    private int payloadLimit = 20, recoveries, probes;
    private final ArrayDeque<byte[]> outgoing = new ArrayDeque<>();
    private Runnable timer, writeTimer;
    private NinebotCrypto crypto;
    private NinebotCrypto.Assembler assembler = new NinebotCrypto.Assembler();
    private byte[] serial, key;
    private long readyUntil;

    DashBle(Core core) { this.core = core; }

    boolean paired() { return core.prefs.contains("ble_key"); }
    String pairedName() { return core.prefs.getString("ble_name", ""); }
    boolean busy() { return phase != Phase.IDLE; }
    boolean navigating() { return phase == Phase.ACTIVE; }
    void forget() { if (!busy()) { core.prefs.edit().remove("ble_key").remove("ble_name").remove("ble_address").remove("ble_serial").apply(); core.changed(); } }

    private BluetoothAdapter adapter() {
        BluetoothManager m = core.context.getSystemService(BluetoothManager.class);
        return m == null ? null : m.getAdapter();
    }

    private boolean ready() {
        String p = Build.VERSION.SDK_INT >= 31 ? Manifest.permission.BLUETOOTH_CONNECT : Manifest.permission.ACCESS_FINE_LOCATION;
        if (core.context.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) { update(phase, "Allow the Bluetooth permission first"); return false; }
        if (adapter() == null || !adapter().isEnabled()) { update(phase, "Turn on Bluetooth first"); return false; }
        return true;
    }

    void scan() {
        if (busy() || !ready()) return;
        found.clear();
        scan = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                core.main.post(() -> {
                    ScanRecord rec = r.getScanRecord();
                    if (scan != this || rec == null) return;
                    for (int company : new int[]{0x0f1f, 0x434e, 0x424e}) {
                        byte[] d = rec.getManufacturerSpecificData(company);
                        if (d == null) continue;
                        int len = NinebotCrypto.advertisement(company, d);
                        String name = rec.getDeviceName();
                        String address = r.getDevice().getAddress();
                        if (len < 0 || name == null || name.isBlank()) {
                            if (found.put(address + "?", new Vehicle(null, "", 0)) == null) core.log("Unrecognised Ninebot advert " + name + ": " + DashLink.hex(d, d.length));
                        } else if (found.put(address, new Vehicle(address, name, len)) == null) core.log("Found scooter " + name);
                        core.changed();
                    }
                });
            }
            @Override public void onScanFailed(int code) { core.main.post(() -> finish("Bluetooth scan failed (" + code + ")")); }
        };
        update(Phase.SCAN, "Scanning for your scooter…");
        try { adapter().getBluetoothLeScanner().startScan(scan); later(12_000, () -> finish("Scan finished")); }
        catch (Exception e) { finish("Could not scan: " + e.getMessage()); }
    }

    void pair(Vehicle v) {
        if (phase == Phase.SCAN) finish("");
        if (busy() || !ready()) return;
        pairing = true;
        recoveries = 0;
        connect(v);
    }

    void wake() {
        if (phase == Phase.SCAN) finish("");
        if (busy() || !ready()) { core.woke(false, status); return; }
        pairing = false;
        connect(new Vehicle(core.prefs.getString("ble_address", ""), pairedName(), core.prefs.getInt("ble_serial", 0)));
    }

    void stopNavigation() {
        if (pairing || phase == Phase.IDLE || phase == Phase.SCAN || phase == Phase.STOP) return;
        if (phase == Phase.START || phase == Phase.ACTIVE) {
            update(Phase.STOP, "Returning the dash to normal…");
            if (send(0x23, 0x71, 0, new byte[]{0})) later(800, () -> finish("Bluetooth disconnected"));
        } else finish("Wake cancelled");
    }

    void cancel() { if (pairing || phase == Phase.SCAN) finish("Cancelled"); }

    private void connect(Vehicle v) {
        closeLink();
        vehicle = v;
        assembler = new NinebotCrypto.Assembler();
        readyUntil = 0;
        probes = 0;
        update(Phase.CONNECT, "Connecting to " + v.name() + "…");
        try {
            crypto = new NinebotCrypto(v.name());
            gatt = adapter().getRemoteDevice(v.address()).connectGatt(core.context, false, callback, BluetoothDevice.TRANSPORT_LE);
            later(20_000, () -> fail("Scooter did not answer over Bluetooth. Is it switched on and nearby?"));
        } catch (Exception e) { fail("Could not connect: " + e.getMessage()); }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int state) {
            on(g, () -> {
                if (st == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
                    if (phase != Phase.CONNECT) return;
                    update(Phase.MTU, "Connected, negotiating…");
                    if (!g.requestMtu(247)) fail("MTU request failed"); else later(8_000, () -> fail("MTU request timed out"));
                } else if (phase == Phase.STOP) finish("Bluetooth disconnected");
                else if (pairing && phase == Phase.CONNECT && st == 133) recoverPairing();
                else fail("Bluetooth disconnected (" + st + ")");
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int st) {
            on(g, () -> {
                if (phase != Phase.MTU) return;
                if (st != BluetoothGatt.GATT_SUCCESS || mtu < 46) { fail("Bluetooth packet size too small (" + mtu + ")"); return; }
                payloadLimit = Math.min(mtu - 3, 512);
                update(Phase.DISCOVER, "Looking up scooter services…");
                if (!g.discoverServices()) fail("Service discovery failed"); else later(12_000, () -> fail("Service discovery timed out"));
            });
        }
        @SuppressWarnings("deprecation")
        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            on(g, () -> {
                if (phase != Phase.DISCOVER) return;
                BluetoothGattService s = g.getService(SERVICE);
                write = s == null ? null : s.getCharacteristic(WRITE);
                BluetoothGattCharacteristic n = s == null ? null : s.getCharacteristic(NOTIFY);
                BluetoothGattDescriptor d = n == null ? null : n.getDescriptor(CCCD);
                if (write == null || d == null || !g.setCharacteristicNotification(n, true)) { fail("This scooter has no Ninebot Bluetooth service"); return; }
                byte[] v = (n.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) ok = g.writeDescriptor(d, v) == 0;
                else { d.setValue(v); ok = g.writeDescriptor(d); }
                if (!ok) fail("Could not subscribe to scooter messages");
            });
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            on(g, () -> {
                if (phase != Phase.DISCOVER) return;
                if (st != BluetoothGatt.GATT_SUCCESS) { fail("Scooter refused message subscription"); return; }
                update(Phase.PREPARE, "Reading scooter parameters…");
                handshake(0x04, 0x5b, new byte[0], 3, 2_000, "Scooter did not send its parameters");
            });
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (NOTIFY.equals(c.getUuid())) received(g, value.clone());
        }
        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33 && NOTIFY.equals(c.getUuid()) && c.getValue() != null) received(g, c.getValue().clone());
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            on(g, () -> {
                if (!sending) return;
                core.main.removeCallbacks(writeTimer);
                sending = false;
                if (st != BluetoothGatt.GATT_SUCCESS) fail("Bluetooth write failed (" + st + ")"); else pump();
            });
        }
    };

    private void on(BluetoothGatt g, Runnable r) { core.main.post(() -> { if (gatt == g) r.run(); }); }

    private void received(BluetoothGatt g, byte[] bytes) {
        on(g, () -> assembler.append(bytes, wire -> {
            if (gatt != g || crypto == null) return;
            try { handle(crypto.decode(wire)); }
            catch (NinebotCrypto.StaleSerial ignored) { }
            catch (GeneralSecurityException e) {
                if (phase == Phase.PAIR && readyUntil == 0) recoverPairing();
                else if (phase == Phase.AUTH) fail("The scooter rejected our key. Pair again.");
                else core.log("Bluetooth: ignored an undecodable message");
            }
        }));
    }

    private void handle(NinebotCrypto.Frame f) throws GeneralSecurityException {
        if (f.dst != 0x3e) return;
        if (f.src == 0x23 && f.command == 0x71) {
            if (phase == Phase.START && f.isNavigationAck()) {
                update(Phase.ACTIVE, "Dash is in navigation mode");
                core.woke(true, status);
            } else if ((phase == Phase.START || phase == Phase.ACTIVE) && f.index == 0x30) send(0x23, 0x71, 0x30, new byte[]{1});
            else if (phase == Phase.ACTIVE && f.index == 0xff && f.payload.length == 1 && f.payload[0] == 0) {
                send(0x23, 0x71, 0xff, new byte[0]);
                update(Phase.STOP, "Navigation closed on the dash");
                later(800, () -> finish("Navigation closed on the dash"));
                core.stop("Navigation closed on the dash");
            }
            return;
        }
        if (f.src != 0x04) return;
        if (phase == Phase.PREPARE && f.command == 0x5b) prepare(f);
        else if (phase == Phase.PAIR && f.command == 0x5c && f.index == 0 && readyUntil == 0) {
            readyUntil = SystemClock.elapsedRealtime() + 60_000;
            update(Phase.PAIR, "Press the P button on the scooter once, now");
            pressP = true;
            core.changed();
            pairProbe();
        } else if (phase == Phase.PAIR && f.command == 0x5c && f.index == 1) authenticate();
        else if (phase == Phase.AUTH && f.command == 0x5d) {
            if (f.index != 1) fail("The scooter rejected our key. Pair again.");
            else if (pairing) {
                try { save(); finish("Paired with " + vehicle.name()); }
                catch (Exception e) { fail("Could not save the key: " + e.getMessage()); }
            } else {
                update(Phase.START, "Asking the dash to open navigation…");
                handshake(0x23, 0x71, new byte[]{1}, 5, 1_000, "The dash did not open navigation");
            }
        }
    }

    private void prepare(NinebotCrypto.Frame f) throws GeneralSecurityException {
        int remaining = f.payload.length - 16;
        int len = vehicle.serialLength() > 0 && vehicle.serialLength() <= remaining ? vehicle.serialLength() : remaining;
        if (len < 1 || len > 64) { fail("Unexpected scooter parameters (" + f.payload.length + " bytes)"); return; }
        serial = Arrays.copyOfRange(f.payload, 16, 16 + len);
        crypto.startSession(Arrays.copyOf(f.payload, 16));
        if (pairing) {
            key = new byte[32];
            new SecureRandom().nextBytes(key);
            update(Phase.PAIR, "Preparing the scooter. Do not press P yet.");
            pairProbe();
        } else {
            try { key = f.index != 0 ? load() : null; } catch (Exception e) { key = null; }
            if (key == null) fail("Saved key is not usable. Pair again."); else authenticate();
        }
    }

    private void authenticate() throws GeneralSecurityException {
        crypto.authenticateWith(key);
        update(Phase.AUTH, "Authenticating…");
        handshake(0x04, 0x5d, serial, 3, 2_000, "Authentication timed out. Pair again.");
    }

    private void handshake(int dst, int cmd, byte[] payload, int count, long delay, String failure) {
        if (count == 0) { fail(failure); return; }
        boolean wait = sending || !outgoing.isEmpty();
        if (wait || send(dst, cmd, 0, payload)) later(delay, () -> handshake(dst, cmd, payload, wait ? count : count - 1, delay, failure));
    }

    private void pairProbe() {
        if (readyUntil == 0 && probes++ >= 8) { recoverPairing(); return; }
        if (readyUntil != 0 && SystemClock.elapsedRealtime() >= readyUntil) { fail("P was not pressed in time. Pair again."); return; }
        if (sending || !outgoing.isEmpty() || send(0x04, 0x5c, 0, key)) later(1_000, this::pairProbe);
    }

    private void recoverPairing() {
        Vehicle v = vehicle;
        if (recoveries++ >= 2) { fail("The scooter did not enter pairing mode. Try again."); return; }
        closeLink();
        update(Phase.CONNECT, "Retrying. Do not press P yet.");
        later(1_500, () -> connect(v));
    }

    private boolean send(int dst, int cmd, int index, byte[] payload) {
        try {
            byte[] p = crypto.encode(dst, cmd, index, payload);
            for (int i = 0; i < p.length; i += payloadLimit) outgoing.add(Arrays.copyOfRange(p, i, Math.min(i + payloadLimit, p.length)));
            pump();
            return gatt != null;
        } catch (Exception e) { fail("Bluetooth send failed: " + e.getMessage()); return false; }
    }

    @SuppressWarnings("deprecation")
    private void pump() {
        if (sending || gatt == null || write == null) return;
        byte[] p = outgoing.poll();
        if (p == null) return;
        int type = (write.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) ok = gatt.writeCharacteristic(write, p, type) == 0;
        else { write.setWriteType(type); write.setValue(p); ok = gatt.writeCharacteristic(write); }
        if (!ok) { fail("Bluetooth write rejected"); return; }
        sending = true;
        writeTimer = () -> fail("Bluetooth write timed out");
        core.main.postDelayed(writeTimer, 2_000);
    }

    private void update(Phase next, String message) {
        cancelTimer();
        phase = next;
        status = message;
        pressP = false;
        if (!message.isEmpty()) core.log("Bluetooth: " + message);
        core.changed();
    }

    private void fail(String message) {
        boolean tell = !pairing && phase != Phase.IDLE && phase != Phase.SCAN && phase != Phase.STOP;
        finish(message);
        if (tell) core.woke(false, message);
    }

    private void finish(String message) {
        if (scan != null) {
            ScanCallback s = scan;
            scan = null;
            try { adapter().getBluetoothLeScanner().stopScan(s); } catch (Exception ignored) { }
        }
        closeLink();
        pairing = false;
        update(Phase.IDLE, message);
    }

    private void closeLink() {
        cancelTimer();
        if (writeTimer != null) core.main.removeCallbacks(writeTimer);
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) try { g.disconnect(); g.close(); } catch (Exception ignored) { }
        write = null;
        sending = false;
        payloadLimit = 20;
        outgoing.clear();
        if (key != null) Arrays.fill(key, (byte) 0);
        key = null;
        crypto = null;
    }

    private void cancelTimer() { if (timer != null) core.main.removeCallbacks(timer); timer = null; }
    private void later(long ms, Runnable r) { cancelTimer(); timer = r; core.main.postDelayed(r, ms); }

    // The scooter key is stored encrypted with a key that never leaves the phone's keystore.
    private void save() throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, secret());
        String data = Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(key), Base64.NO_WRAP);
        core.prefs.edit().putString("ble_key", data).putString("ble_name", vehicle.name())
                .putString("ble_address", vehicle.address()).putInt("ble_serial", vehicle.serialLength()).apply();
    }

    private byte[] load() throws Exception {
        String[] parts = core.prefs.getString("ble_key", "").split(":");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, secret(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)));
        return c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP));
    }

    private SecretKey secret() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.getKey(ALIAS, null) instanceof SecretKey k) return k;
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }
}
