package dev.v70cast;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.IBinder;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;

/** Keeps casting alive while you use other apps. */
public class CastService extends Service {
    static final String STOP = "stop", DATA = "data";
    private ScreenSource source;
    private View overlay;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        Core core = Core.get(this);
        if (intent == null || STOP.equals(intent.getAction())) { core.stop("Stopped"); end(); return START_NOT_STICKY; }
        Intent data = intent.getParcelableExtra(DATA);
        if (core.casting) return START_NOT_STICKY; // stop first
        try {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | (data == null ? 0 : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            startForeground(1, notification(), type);
            if (data == null) core.start(new ScreenSource.TestPattern(), this::end);
            else {
                MediaProjection p = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, data);
                source = new ScreenSource(core, core.screen());
                source.start(p, () -> core.stop("Android ended the screen capture"));
                showOverlay(core);
                core.start(source, this::end);
            }
        } catch (Exception e) {
            core.log("Could not start: " + e);
            core.status("Could not start casting");
            end();
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("cast", "Casting", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CastService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "cast").setSmallIcon(R.drawable.icon).setContentTitle("Casting to your dash")
                .setContentIntent(open).setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    /** An invisible 1-pixel window that keeps the screen on, and optionally turns it sideways or dims it. */
    private void showOverlay(Core core) {
        if (!Settings.canDrawOverlays(this)) { core.log("No overlay permission: keep the screen on yourself"); return; }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT);
        if (core.prefs.getBoolean("landscape", true)) lp.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        if (core.prefs.getBoolean("dim", false)) lp.screenBrightness = 0.01f;
        overlay = new View(this);
        try { getSystemService(WindowManager.class).addView(overlay, lp); }
        catch (Exception e) { overlay = null; core.log("Overlay failed: " + e); }
    }

    private void end() {
        if (overlay != null) { getSystemService(WindowManager.class).removeView(overlay); overlay = null; }
        if (source != null) { source.close(); source = null; }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() { Core.get(this).stop("Stopped"); super.onDestroy(); }
}
