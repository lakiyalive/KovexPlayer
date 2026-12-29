package com.kovexplay.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 7001;

    private TextView tvStatus, tvIp, tvAcc, tvPcs;
    private Button btnHost;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean listening = true;
    private DatagramSocket listenSock;
    private final Map<String, String> nearbyPcs = new ConcurrentHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        tvIp = findViewById(R.id.tv_ip);
        tvAcc = findViewById(R.id.tv_acc);
        tvPcs = findViewById(R.id.tv_pcs);
        Button btnAcc = findViewById(R.id.btn_acc);
        btnHost = findViewById(R.id.btn_host);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 10);
        }

        btnAcc.setOnClickListener(v -> {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "Turn ON 'KovexPlay Touch Control'", Toast.LENGTH_LONG).show();
        });

        btnHost.setOnClickListener(v -> {
            if (KovexPlayService.hosting) {
                Intent stop = new Intent(this, KovexPlayService.class);
                stop.setAction("STOP");
                startService(stop);
                ui.postDelayed(this::refreshUi, 400);
            } else {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm != null) startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
            }
        });

        startPcDiscoveryListener();
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
    }

    private String getWifiIp() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                return Formatter.formatIpAddress(wm.getConnectionInfo().getIpAddress());
            }
        } catch (Throwable ignored) {}
        return "0.0.0.0";
    }

    private void refreshUi() {
        boolean accOn = KovexTouchService.isRunning();
        tvAcc.setText("Touch Control Permission: " + (accOn ? "ON ✓" : "OFF (Required for keys)"));
        tvAcc.setTextColor(Color.parseColor(accOn ? "#22C55E" : "#FCA5A5"));

        tvIp.setText("Phone Wi-Fi IP: " + getWifiIp());

        if (KovexPlayService.hosting) {
            tvStatus.setText("● Hosting Live — Visible to Nearby PCs");
            tvStatus.setTextColor(Color.parseColor("#22C55E"));
            btnHost.setText("Stop Hosting");
        } else {
            tvStatus.setText("● Ready — Not Hosting");
            tvStatus.setTextColor(Color.parseColor("#F59E0B"));
            btnHost.setText("2. Start Hosting (Show on PC)");
        }
    }

    private void startPcDiscoveryListener() {
        new Thread(() -> {
            try {
                listenSock = new DatagramSocket(null);
                listenSock.setReuseAddress(true);
                listenSock.bind(new InetSocketAddress(KovexPlayService.DISCOVERY_PORT));
                byte[] buf = new byte[2048];
                while (listening) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    listenSock.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                    try {
                        JSONObject obj = new JSONObject(msg);
                        if ("KOVEXPLAY_BEACON".equals(obj.optString("type")) && "pc".equals(obj.optString("role"))) {
                            String id = obj.optString("id");
                            String name = obj.optString("name", "KovexPlay PC");
                            String ip = pkt.getAddress().getHostAddress();
                            nearbyPcs.put(id, "💻 " + name + " (" + ip + ")");
                            ui.post(this::renderPcs);
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    private void renderPcs() {
        if (nearbyPcs.isEmpty()) {
            tvPcs.setText("Scanning for KovexPlay PC…\nOpen KovexPlay on your PC on the same Wi-Fi.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : nearbyPcs.values()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(line).append("  ✓ Ready");
        }
        tvPcs.setText(sb.toString());
        tvPcs.setTextColor(Color.parseColor("#E2E8F0"));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, KovexPlayService.class);
            svc.putExtra("code", resultCode);
            svc.putExtra("data", data);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "KovexPlay Hosting started!", Toast.LENGTH_SHORT).show();
            ui.postDelayed(this::refreshUi, 600);
        }
    }

    @Override
    protected void onDestroy() {
        listening = false;
        try { if (listenSock != null) listenSock.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
