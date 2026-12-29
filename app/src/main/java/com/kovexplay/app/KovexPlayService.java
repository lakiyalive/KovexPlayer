package com.kovexplay.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Point;
import android.view.Display;
import android.view.WindowManager;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Base64;
import android.util.DisplayMetrics;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

public class KovexPlayService extends Service {
    public static final int DISCOVERY_PORT = 45454;
    public static final int WS_PORT = 45455;
    public static final int STREAM_PORT = 45456;
    private static final String CHANNEL_ID = "kovexplay_host";

    public static volatile boolean hosting = false;
    private static final String DEVICE_ID = "and-" + UUID.randomUUID().toString().substring(0, 8);

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread captureThread;
    private Handler captureHandler;

    private volatile int targetMaxW = 1280;
    private volatile int targetFps = 30;
    private volatile int targetQuality = 68;
    private volatile long lastFrameMs = 0L;
    private volatile byte[] lastJpeg = null;
    private final Object frameLock = new Object();

    private Bitmap rawBmp = null;
    private Bitmap cropBmp = null;
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream(131072);

    private volatile boolean running = false;
    private ServerSocket mjpegServer;
    private ServerSocket wsServer;
    private DatagramSocket udpSocket;

    private int capW = 1280;
    private int capH = 720;
    private volatile int lastRawW = 0;
    private volatile int lastRawH = 0;
    private volatile int lastRot = -1;
    private DisplayManager.DisplayListener displayListener;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "STOP".equals(intent.getAction())) {
            stopHosting();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundNotif();
        int resCode = intent.getIntExtra("code", Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra("data");
        if (resCode == Activity.RESULT_OK && data != null) {
            running = true;
            hosting = true;
            startProjection(resCode, data);
            startServers();
            startUdpBeacon();
        }
        return START_STICKY;
    }

    private void startForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "KovexPlay Hosting", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = nb.setContentTitle("KovexPlay Active")
                .setContentText("Sharing screen & waiting for PC on Wi-Fi")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(101, n);
        }
    }

    private void startProjection(int resCode, Intent data) {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        mediaProjection = mpm.getMediaProjection(resCode, data);
        if (mediaProjection == null) return;
        mediaProjection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopHosting();
                stopSelf();
            }
        }, null);

        captureThread = new HandlerThread("KovexCapture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        DisplayManager dman = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        if (dman != null && displayListener == null) {
            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                @Override public void onDisplayRemoved(int displayId) {}
                @Override public void onDisplayChanged(int displayId) {
                    checkRotationChange();
                }
            };
            dman.registerDisplayListener(displayListener, captureHandler);
        }
        rebuildVirtualDisplay();
    }

    private void checkRotationChange() {
        if (!running || mediaProjection == null) return;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) return;
            Display disp = wm.getDefaultDisplay();
            int rot = disp.getRotation();
            Point pt = new Point();
            disp.getRealSize(pt);
            if (rot != lastRot || (pt.x > 0 && pt.y > 0 && (pt.x != lastRawW || pt.y != lastRawH))) {
                rebuildVirtualDisplay();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (captureHandler != null) {
            captureHandler.postDelayed(this::checkRotationChange, 150);
        }
    }

    private synchronized void rebuildVirtualDisplay() {
        if (mediaProjection == null) return;
        try {
            DisplayManager dman = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dman != null && displayListener != null) {
                dman.unregisterDisplayListener(displayListener);
                displayListener = null;
            }
        } catch (Throwable ignored) {}
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int sw = dm.widthPixels;
        int sh = dm.heightPixels;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display disp = wm.getDefaultDisplay();
                Point pt = new Point();
                disp.getRealSize(pt);
                if (pt.x > 0 && pt.y > 0) {
                    sw = pt.x;
                    sh = pt.y;
                }
                lastRot = disp.getRotation();
            }
        } catch (Throwable ignored) {}
        lastRawW = sw;
        lastRawH = sh;
        float maxSide = Math.max(sw, sh);
        float scale = maxSide > targetMaxW ? (targetMaxW / maxSide) : 1f;
        capW = Math.max(320, Math.round(sw * scale) & ~1);
        capH = Math.max(240, Math.round(sh * scale) & ~1);

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(reader -> {
            Image img = null;
            try {
                img = reader.acquireLatestImage();
                if (img == null) return;
                long now = System.currentTimeMillis();
                long minGap = 1000L / Math.max(10, targetFps);
                if (now - lastFrameMs < minGap) return;
                lastFrameMs = now;

                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * capW;
                int bmpW = capW + Math.max(0, rowPadding / Math.max(1, pixelStride));

                if (rawBmp == null || rawBmp.getWidth() != bmpW || rawBmp.getHeight() != capH) {
                    if (rawBmp != null) rawBmp.recycle();
                    rawBmp = Bitmap.createBitmap(bmpW, capH, Bitmap.Config.ARGB_8888);
                }
                rawBmp.copyPixelsFromBuffer(buf);

                Bitmap outBmp = rawBmp;
                if (bmpW != capW) {
                    if (cropBmp == null || cropBmp.getWidth() != capW || cropBmp.getHeight() != capH) {
                        if (cropBmp != null) cropBmp.recycle();
                        cropBmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888);
                    }
                    android.graphics.Canvas c = new android.graphics.Canvas(cropBmp);
                    c.drawBitmap(rawBmp, 0, 0, null);
                    outBmp = cropBmp;
                }

                baos.reset();
                outBmp.compress(Bitmap.CompressFormat.JPEG, targetQuality, baos);
                byte[] jpeg = baos.toByteArray();
                synchronized (frameLock) {
                    lastJpeg = jpeg;
                    frameLock.notifyAll();
                }
            } catch (Throwable ignored) {
            } finally {
                if (img != null) { try { img.close(); } catch (Throwable ignored) {} }
            }
        }, captureHandler);

        virtualDisplay = mediaProjection.createVirtualDisplay(
                "KovexPlayDisplay", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, captureHandler
        );
    }

    private void startServers() {
        // MJPEG HTTP Stream Server
        new Thread(() -> {
            try {
                mjpegServer = new ServerSocket(STREAM_PORT);
                while (running) {
                    Socket s = mjpegServer.accept();
                    new Thread(() -> handleMjpegClient(s)).start();
                }
            } catch (Throwable ignored) {}
        }).start();

        // RFC-6455 WebSocket Control Server
        new Thread(() -> {
            try {
                wsServer = new ServerSocket(WS_PORT);
                while (running) {
                    Socket s = wsServer.accept();
                    new Thread(() -> handleWsClient(s)).start();
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void handleMjpegClient(Socket s) {
        try {
            s.setTcpNoDelay(true);
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {}

            OutputStream out = s.getOutputStream();
            String hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=kxframe\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Connection: close\r\n" +
                    "Access-Control-Allow-Origin: *\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            byte[] lastSent = null;
            while (running && !s.isClosed()) {
                byte[] frame;
                synchronized (frameLock) {
                    if (lastJpeg == null || lastJpeg == lastSent) {
                        frameLock.wait(250);
                    }
                    frame = lastJpeg;
                }
                if (frame == null) continue;
                lastSent = frame;
                String part = "--kxframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + frame.length + "\r\n\r\n";
                out.write(part.getBytes(StandardCharsets.US_ASCII));
                out.write(frame);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } catch (Throwable ignored) {
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void handleWsClient(Socket s) {
        try {
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
            String line;
            String wsKey = null;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                    wsKey = line.substring(18).trim();
                }
            }
            if (wsKey == null) { s.close(); return; }

            String accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)),
                    Base64.NO_WRAP
            );
            String resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            while (running && !s.isClosed()) {
                int b1 = in.read();
                int b2 = in.read();
                if (b1 == -1 || b2 == -1) break;
                int opcode = b1 & 0x0F;
                if (opcode == 8) break; // Close
                boolean masked = (b2 & 0x80) != 0;
                int len = b2 & 0x7F;
                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    break;
                }
                byte[] mask = new byte[4];
                if (masked) {
                    int mr = 0;
                    while (mr < 4) {
                        int r = in.read(mask, mr, 4 - mr);
                        if (r <= 0) break;
                        mr += r;
                    }
                }
                byte[] payload = new byte[len];
                int pr = 0;
                while (pr < len) {
                    int r = in.read(payload, pr, len - pr);
                    if (r <= 0) break;
                    pr += r;
                }
                if (masked) {
                    for (int i = 0; i < len; i++) payload[i] ^= mask[i % 4];
                }
                if (opcode == 1) {
                    handleCommand(new String(payload, StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void handleCommand(String jsonStr) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            String t = obj.optString("t", "");
            KovexTouchService ts = KovexTouchService.getInstance();
            if ("rot".equals(t)) {
                if (captureHandler != null) captureHandler.post(this::rebuildVirtualDisplay);
                return;
            }
            if ("cfg".equals(t)) {
                int w = obj.optInt("w", 1280);
                int fps = obj.optInt("fps", 30);
                int q = obj.optInt("q", 68);
                targetFps = Math.max(10, Math.min(60, fps));
                targetQuality = Math.max(30, Math.min(95, q));
                if (w != targetMaxW) {
                    targetMaxW = Math.max(480, Math.min(1920, w));
                    if (captureHandler != null) captureHandler.post(this::rebuildVirtualDisplay);
                }
                return;
            }
            if (ts == null) return;
            if ("down".equals(t)) {
                ts.pointerDown(obj.optInt("id", 0), (float) obj.optDouble("x", 0.5), (float) obj.optDouble("y", 0.5));
            } else if ("move".equals(t)) {
                ts.pointerMove(obj.optInt("id", 0), (float) obj.optDouble("x", 0.5), (float) obj.optDouble("y", 0.5));
            } else if ("up".equals(t)) {
                ts.pointerUp(obj.optInt("id", 0), (float) obj.optDouble("x", 0.5), (float) obj.optDouble("y", 0.5));
            } else if ("tap".equals(t)) {
                ts.doTap((float) obj.optDouble("x", 0.5), (float) obj.optDouble("y", 0.5));
            } else if ("key".equals(t)) {
                ts.doGlobalKey(obj.optString("k", ""));
            }
        } catch (Throwable ignored) {}
    }

    private void startUdpBeacon() {
        new Thread(() -> {
            try {
                udpSocket = new DatagramSocket();
                udpSocket.setBroadcast(true);
                InetAddress bcast = InetAddress.getByName("255.255.255.255");
                while (running) {
                    JSONObject beacon = new JSONObject();
                    beacon.put("type", "KOVEXPLAY_BEACON");
                    beacon.put("role", "phone");
                    beacon.put("id", DEVICE_ID);
                    beacon.put("name", Build.MANUFACTURER + " " + Build.MODEL);
                    beacon.put("wsPort", WS_PORT);
                    beacon.put("streamPort", STREAM_PORT);
                    beacon.put("w", capW);
                    beacon.put("h", capH);
                    byte[] bytes = beacon.toString().getBytes(StandardCharsets.UTF_8);
                    DatagramPacket pkt = new DatagramPacket(bytes, bytes.length, bcast, DISCOVERY_PORT);
                    udpSocket.send(pkt);
                    Thread.sleep(1500);
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void stopHosting() {
        running = false;
        hosting = false;
        try { if (udpSocket != null) udpSocket.close(); } catch (Throwable ignored) {}
        try { if (mjpegServer != null) mjpegServer.close(); } catch (Throwable ignored) {}
        try { if (wsServer != null) wsServer.close(); } catch (Throwable ignored) {}
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Throwable ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        try { if (mediaProjection != null) mediaProjection.stop(); } catch (Throwable ignored) {}
        try { if (captureThread != null) captureThread.quitSafely(); } catch (Throwable ignored) {}
        if (rawBmp != null) { try { rawBmp.recycle(); } catch (Throwable ignored) {} rawBmp = null; }
        if (cropBmp != null) { try { cropBmp.recycle(); } catch (Throwable ignored) {} cropBmp = null; }
    }

    @Override
    public void onDestroy() {
        stopHosting();
        super.onDestroy();
    }
}
