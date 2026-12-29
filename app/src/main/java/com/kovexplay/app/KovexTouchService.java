package com.kovexplay.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Build;
import android.graphics.Point;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class KovexTouchService extends AccessibilityService {
    private static volatile KovexTouchService instance;

    private static class PointerState {
        float lastX;
        float lastY;
        GestureDescription.StrokeDescription stroke;
    }

    private final Map<Integer, PointerState> pointers = new ConcurrentHashMap<>();

    public static KovexTouchService getInstance() {
        return instance;
    }

    public static boolean isRunning() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not needed; gesture injection only
    }

    @Override
    public void onInterrupt() {
        pointers.clear();
    }

    @Override
    public void onDestroy() {
        pointers.clear();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private float[] toScreenPx(float nx, float ny) {
        int w = 0;
        int h = 0;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display disp = wm.getDefaultDisplay();
                Point pt = new Point();
                disp.getRealSize(pt);
                w = pt.x;
                h = pt.y;
            }
        } catch (Throwable ignored) {}
        if (w <= 0 || h <= 0) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        float x = Math.max(1f, Math.min(w - 2f, nx * w));
        float y = Math.max(1f, Math.min(h - 2f, ny * h));
        return new float[]{x, y};
    }

    public void pointerDown(int id, float nx, float ny) {
        float[] pt = toScreenPx(nx, ny);
        Path p = new Path();
        p.moveTo(pt[0], pt[1]);
        PointerState st = new PointerState();
        st.lastX = pt[0];
        st.lastY = pt[1];
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                st.stroke = new GestureDescription.StrokeDescription(p, 0, 50, true);
                pointers.put(id, st);
                GestureDescription.Builder b = new GestureDescription.Builder();
                b.addStroke(st.stroke);
                dispatchGesture(b.build(), null, null);
            } else {
                GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 50);
                GestureDescription.Builder b = new GestureDescription.Builder();
                b.addStroke(s);
                dispatchGesture(b.build(), null, null);
            }
        } catch (Throwable ignored) {}
    }

    public void pointerMove(int id, float nx, float ny) {
        float[] pt = toScreenPx(nx, ny);
        PointerState st = pointers.get(id);
        if (st == null || st.stroke == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            Path p = new Path();
            p.moveTo(st.lastX, st.lastY);
            p.lineTo(pt[0], pt[1]);
            GestureDescription.StrokeDescription cont = st.stroke.continueStroke(p, 0, 20, true);
            st.lastX = pt[0];
            st.lastY = pt[1];
            st.stroke = cont;
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(cont);
            dispatchGesture(b.build(), null, null);
        } catch (Throwable ignored) {
            pointers.remove(id);
        }
    }

    public void pointerUp(int id, float nx, float ny) {
        float[] pt = toScreenPx(nx, ny);
        PointerState st = pointers.remove(id);
        if (st != null && st.stroke != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Path p = new Path();
                p.moveTo(st.lastX, st.lastY);
                p.lineTo(pt[0], pt[1]);
                GestureDescription.StrokeDescription end = st.stroke.continueStroke(p, 0, 15, false);
                GestureDescription.Builder b = new GestureDescription.Builder();
                b.addStroke(end);
                dispatchGesture(b.build(), null, null);
            } catch (Throwable ignored) {}
        }
    }

    public void doTap(float nx, float ny) {
        float[] pt = toScreenPx(nx, ny);
        Path p = new Path();
        p.moveTo(pt[0], pt[1]);
        try {
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 35);
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(s);
            dispatchGesture(b.build(), null, null);
        } catch (Throwable ignored) {}
    }

    public void doGlobalKey(String k) {
        if ("back".equals(k)) performGlobalAction(GLOBAL_ACTION_BACK);
        else if ("home".equals(k)) performGlobalAction(GLOBAL_ACTION_HOME);
        else if ("recents".equals(k)) performGlobalAction(GLOBAL_ACTION_RECENTS);
    }
}
