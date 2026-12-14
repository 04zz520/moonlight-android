package com.limelight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.utils.ServerHelper;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/**
 * Keeps the live Moonlight process at foreground-service priority while the user
 * temporarily switches to another Android app. Removing the app task is treated
 * as an explicit request to end the host session.
 */
public final class StreamSessionService extends Service {
    private static final String ACTION_START = "com.limelight.session.START";
    private static final String ACTION_QUIT = "com.limelight.session.QUIT";
    private static final String CHANNEL_ID = "active_stream_session";
    private static final int NOTIFICATION_ID = 7201;

    private static final StreamLease lease = new StreamLease();
    private static final String EXTRA_OWNER = "com.limelight.session.OWNER";
    private long sessionId;
    private Bundle sessionExtras;

    public static long start(Context context, Intent gameIntent) {
        long id = lease.begin();
        Intent intent = new Intent(context, StreamSessionService.class)
                .setAction(ACTION_START)
                .putExtras(gameIntent)
                .putExtra(EXTRA_OWNER, id);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            return id;
        } catch (IllegalStateException | SecurityException denied) {
            // Some ROMs reject foreground starts if the user leaves during launch.
            LimeLog.warning("Stream service start denied: " + denied);
            lease.release(id, false);
            return 0;
        }
    }

    public static void detach(Context context, long id) {
        if (lease.release(id, false)) {
            context.stopService(new Intent(context, StreamSessionService.class));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.stream_session_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.stream_session_channel_description));
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_QUIT.equals(action)) {
            if (intent.getLongExtra(EXTRA_OWNER, 0) == sessionId) quitHostAndStop();
            if (sessionId == 0) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            sessionExtras = intent.getExtras() != null ? new Bundle(intent.getExtras()) : new Bundle();
            sessionId = intent.getLongExtra(EXTRA_OWNER, 0);
            startForeground(NOTIFICATION_ID, buildNotification());
            if (!lease.owns(sessionId)) stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        quitHostAndStop();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, Game.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (sessionExtras != null) {
            openIntent.putExtras(sessionExtras);
        }
        PendingIntent open = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent quit = PendingIntent.getService(
                this, 1, new Intent(this, StreamSessionService.class).setAction(ACTION_QUIT)
                        .putExtra(EXTRA_OWNER, sessionId),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(R.drawable.app_icon_axi)
                .setContentTitle(getString(R.string.stream_session_notification_title))
                .setContentText(getString(R.string.stream_session_notification_text))
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(
                        R.drawable.app_icon_axi, getString(R.string.stream_session_notification_quit), quit).build())
                .build();
    }

    private void quitHostAndStop() {
        final long id = sessionId;
        if (!lease.beginQuit(id)) return;
        Game.closeForRemovedTask(id);

        StreamReqBean request = buildQuitRequest();
        if (request == null) {
            lease.release(id, true);
            stopForeground(true);
            stopSelf();
            return;
        }
        ServerHelper.doQuit(getApplicationContext(), request, () ->
                new android.os.Handler(getMainLooper()).post(() -> {
            if (!lease.release(id, true)) return;
            stopForeground(true);
            stopSelf();
        }));
    }

    private StreamReqBean buildQuitRequest() {
        if (sessionExtras == null) {
            return null;
        }
        String host = sessionExtras.getString(Game.EXTRA_HOST);
        int port = sessionExtras.getInt(Game.EXTRA_PORT, NvHTTP.DEFAULT_HTTP_PORT);
        String uniqueId = sessionExtras.getString(Game.EXTRA_UNIQUEID);
        if (host == null || uniqueId == null || port <= 0) {
            return null;
        }

        X509Certificate certificate = null;
        byte[] encoded = sessionExtras.getByteArray(Game.EXTRA_SERVER_CERT);
        if (encoded != null) {
            try {
                certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(encoded));
            }
            catch (Exception ignored) {
                return null;
            }
        }

        StreamReqBean request = new StreamReqBean();
        request.setActiveAddress(new ComputerDetails.AddressTuple(host, port));
        request.setHttpsPort(sessionExtras.getInt(Game.EXTRA_HTTPS_PORT, 0));
        request.setUniqueId(uniqueId);
        request.setServerCert(certificate);
        request.setAppName(sessionExtras.getString(Game.EXTRA_APP_NAME));
        return request;
    }
}
