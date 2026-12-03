package com.waterctl.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private WebView web;
    private BluetoothAdapter adapter;
    private SharedPreferences prefs;

    private final Object lock = new Object();
    private volatile int gen = 0;
    private volatile boolean running = false;
    private volatile BluetoothSocket sock;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#06161D"));
        getWindow().setNavigationBarColor(Color.parseColor("#06161D"));

        prefs = getSharedPreferences("wc", MODE_PRIVATE);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#06161D"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsConfirm(WebView v, String url, String msg, final JsResult r) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(msg)
                        .setPositiveButton("OK", (d, w) -> r.confirm())
                        .setNegativeButton("Cancel", (d, w) -> r.cancel())
                        .setOnCancelListener(d -> r.cancel())
                        .show();
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidBT");
        web.loadUrl("file:///android_asset/index.html");

        if (needPerm()) askPerm();
    }

    // ---------- permissions ----------
    private boolean needPerm() {
        return Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED;
    }

    private void askPerm() {
        if (Build.VERSION.SDK_INT >= 31) {
            runOnUiThread(() -> requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN}, 1));
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        js("window.onBtPerm&&window.onBtPerm()");
    }

    @Override
    protected void onDestroy() {
        synchronized (lock) {
            gen++;
            running = false;
            closeSock();
        }
        writer.shutdown();
        super.onDestroy();
    }

    // ---------- helpers ----------
    private void js(final String code) {
        if (web == null) return;
        web.post(() -> web.evaluateJavascript(code, null));
    }

    private void state(String st, String name) {
        js("window.onBtState&&window.onBtState(" + JSONObject.quote(st) + "," + JSONObject.quote(name == null ? "" : name) + ")");
    }

    private void err(String code, String detail, int attempt) {
        js("window.onBtError&&window.onBtError(" + JSONObject.quote(code) + ","
                + JSONObject.quote(detail == null ? "" : detail) + "," + attempt + ")");
    }

    private void closeSock() {
        BluetoothSocket s = sock;
        sock = null;
        try { if (s != null) s.close(); } catch (IOException ignored) { }
    }

    private boolean alive(int my) {
        return my == gen && running;
    }

    private boolean pause(int ms) {
        try { Thread.sleep(ms); return true; } catch (InterruptedException e) { return false; }
    }

    private static String msg(Throwable e) {
        Throwable t = e;
        if (e instanceof InvocationTargetException && e.getCause() != null) t = e.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    /** Tries the same three methods that serial terminal apps use. */
    private BluetoothSocket open(String addr) throws Exception {
        BluetoothDevice d = adapter.getRemoteDevice(addr);
        try { adapter.cancelDiscovery(); } catch (Exception ignored) { }

        StringBuilder errs = new StringBuilder();
        String[] names = {"secure", "insecure", "channel 1"};
        for (int mode = 0; mode < 3; mode++) {
            BluetoothSocket s = null;
            try {
                if (mode == 0) s = d.createRfcommSocketToServiceRecord(SPP);
                else if (mode == 1) s = d.createInsecureRfcommSocketToServiceRecord(SPP);
                else s = (BluetoothSocket) d.getClass()
                        .getMethod("createRfcommSocket", int.class).invoke(d, 1);
                s.connect();
                return s;
            } catch (Exception e) {
                errs.append(names[mode]).append(": ").append(msg(e)).append("\n");
                try { if (s != null) s.close(); } catch (IOException ignored) { }
                Thread.sleep(400);
            }
        }
        throw new IOException(errs.toString().trim());
    }

    /** Keeps connecting to the controller until disconnect() is called. */
    private void loop(final int my, final String addr) {
        boolean was = false;
        boolean permAsked = false;
        int attempt = 0;

        while (alive(my)) {
            if (needPerm()) {
                err("NO_PERMISSION", "", attempt);
                if (!permAsked) { permAsked = true; askPerm(); }
                if (!pause(2500)) return;
                continue;
            }
            if (adapter == null) { err("NO_BT", "", attempt); return; }
            if (!adapter.isEnabled()) {
                err("BT_OFF", "", attempt);
                if (!pause(2500)) return;
                continue;
            }

            attempt++;
            if (!was) state("connecting", "");

            BluetoothSocket s = null;
            String detail = "";
            try {
                s = open(addr);
            } catch (Exception e) {
                detail = msg(e);
            }

            if (s != null) {
                synchronized (lock) {
                    if (!alive(my)) { try { s.close(); } catch (IOException ignored) { } return; }
                    sock = s;
                }
                was = true;
                attempt = 0;
                String nm = "";
                try { nm = adapter.getRemoteDevice(addr).getName(); } catch (Exception ignored) { }
                state("connected", nm);
                try {
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[512];
                    int n;
                    while (alive(my) && (n = in.read(buf)) > 0) {
                        String t = new String(buf, 0, n, StandardCharsets.UTF_8);
                        js("window.onBtData&&window.onBtData(" + JSONObject.quote(t) + ")");
                    }
                } catch (Exception ignored) { }
                try { s.close(); } catch (IOException ignored) { }
                synchronized (lock) { if (sock == s) sock = null; }
                if (alive(my)) state("idle", "");
                was = false;
            } else {
                err("CONNECT_FAILED", detail, attempt);
            }
            if (!pause(3000)) return;
        }
    }

    // ---------- bridge exposed to the web page ----------
    private class Bridge {
        @JavascriptInterface
        public boolean hasPermission() { return !needPerm(); }

        @JavascriptInterface
        public void requestPermission() { askPerm(); }

        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()))));
        }

        @JavascriptInterface
        public void enableBluetooth() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); }
                catch (Exception e) { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
            });
        }

        @JavascriptInterface
        public String getPaired() {
            JSONArray arr = new JSONArray();
            try {
                if (adapter != null) {
                    Set<BluetoothDevice> set = adapter.getBondedDevices();
                    for (BluetoothDevice d : set) {
                        JSONObject o = new JSONObject();
                        o.put("name", d.getName() == null ? "Unnamed" : d.getName());
                        o.put("address", d.getAddress());
                        arr.put(o);
                    }
                }
            } catch (Exception ignored) { }
            return arr.toString();
        }

        @JavascriptInterface
        public void connect(final String addr) {
            if (addr == null || addr.isEmpty()) return;
            synchronized (lock) {
                gen++;
                running = true;
                closeSock();
                final int my = gen;
                new Thread(() -> loop(my, addr)).start();
            }
        }

        @JavascriptInterface
        public void disconnect() {
            synchronized (lock) {
                gen++;
                running = false;
                closeSock();
            }
            state("idle", "");
        }

        @JavascriptInterface
        public void send(final String text) {
            writer.execute(() -> {
                BluetoothSocket s = sock;
                if (s == null) return;
                try {
                    OutputStream o = s.getOutputStream();
                    o.write(text.getBytes(StandardCharsets.UTF_8));
                    o.flush();
                } catch (IOException e) {
                    closeSock();
                }
            });
        }

        @JavascriptInterface
        public String getSaved() { return prefs.getString("addr", ""); }

        @JavascriptInterface
        public void setSaved(String addr) { prefs.edit().putString("addr", addr == null ? "" : addr).apply(); }

        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        }

        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }
}
