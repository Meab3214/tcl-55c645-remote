package com.bandarnet.tclremote;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;

import java.util.concurrent.Executor;

public class MainActivity extends Activity implements BluetoothProfile.ServiceListener {
    private static final int REQUEST_BT_PERMISSIONS = 81;
    private static final int REQUEST_DISCOVERABLE = 82;
    private static final byte[] HID_REPORT_DESCRIPTOR = hex(
            "05 01 09 06 A1 01 85 01 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 " +
            "95 01 75 08 81 01 95 05 75 01 05 08 19 01 29 05 91 02 95 01 75 03 91 01 " +
            "95 06 75 08 15 00 25 65 05 07 19 00 29 65 81 00 C0 " +
            "05 0C 09 01 A1 01 85 02 15 00 26 FF 03 19 00 2A FF 03 75 10 95 01 81 00 C0");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Executor btExecutor = Runnable::run;
    private WebView webView;
    private PyObject backend;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothHidDevice hidDevice;
    private BluetoothDevice connectedHost;
    private boolean bluetoothAppRegistered;
    private boolean bluetoothSetupPending;
    private boolean wifiConnected;

    private final BluetoothHidDevice.Callback hidCallback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean registered) {
            bluetoothAppRegistered = registered;
            if (registered && bluetoothSetupPending) {
                bluetoothSetupPending = false;
                requestDiscoverableMode();
            }
            refreshStatus();
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connectedHost = device;
            } else if (state == BluetoothProfile.STATE_DISCONNECTED && connectedHost != null
                    && connectedHost.getAddress().equals(device.getAddress())) {
                connectedHost = null;
            }
            refreshStatus();
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF090A0B);
        getWindow().setNavigationBarColor(0xFF090A0B);

        startPythonBackend();
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0B0C0E);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setAllowFileAccess(true);
        webView.getSettings().setAllowContentAccess(false);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new NativeRemoteBridge(), "TCLNative");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void startPythonBackend() {
        if (!Python.isStarted()) {
            Python.start(new AndroidPlatform(getApplicationContext()));
        }
        backend = Python.getInstance().getModule("native_backend");
        backend.callAttr("configure", getFilesDir().getAbsolutePath());
        backend.callAttr("start_event_loop");
    }

    private final class NativeRemoteBridge {
        @JavascriptInterface
        public String connectWifi(String host) {
            try {
                String result = backend.callAttr("connect_wifi", host).toJava(String.class);
                JSONObject json = new JSONObject(result);
                wifiConnected = "paired".equals(json.optString("type"));
                refreshStatus();
                return result;
            } catch (Exception exception) {
                return errorJson("تعذر الاتصال عبر Wi-Fi: " + safeMessage(exception));
            }
        }

        @JavascriptInterface
        public String finishPairing(String code) {
            try {
                String result = backend.callAttr("finish_pairing", code).toJava(String.class);
                JSONObject json = new JSONObject(result);
                wifiConnected = "paired".equals(json.optString("type"));
                refreshStatus();
                return result;
            } catch (Exception exception) {
                return errorJson("تعذر إكمال الاقتران: " + safeMessage(exception));
            }
        }

        @JavascriptInterface
        public String sendCommand(String command, String payload) {
            try {
                if (wifiConnected) {
                    String result = backend.callAttr("send_command", command, payload).toJava(String.class);
                    JSONObject json = new JSONObject(result);
                    if (!"error".equals(json.optString("type"))) return result;
                    if (connectedHost == null) return result;
                }
                if (connectedHost != null) return sendBluetoothCommand(command);
                return errorJson("اتصل بالتلفزيون عبر Wi-Fi أو Bluetooth أولًا");
            } catch (Exception exception) {
                return errorJson("تعذر إرسال الأمر: " + safeMessage(exception));
            }
        }

        @JavascriptInterface
        public String startBluetoothPairing() {
            if (!hasBluetoothPermissions()) {
                bluetoothSetupPending = true;
                requestBluetoothPermissions();
                return statusJson("permission_required", "اسمح للتطبيق باستخدام Bluetooth ثم اضغط زر الاقتران مرة أخرى");
            }
            beginBluetoothSetup();
            return statusJson("starting", "اترك التطبيق مفتوحًا، ثم من التلفزيون افتح أجهزة التحكم والملحقات وأضف جهازًا جديدًا");
        }

        @JavascriptInterface
        public String bluetoothStatus() {
            if (connectedHost != null) return statusJson("connected", "Bluetooth متصل");
            if (hidDevice == null) return statusJson("idle", "Bluetooth غير متصل");
            return statusJson(bluetoothAppRegistered ? "discoverable" : "idle", "أكمل الاقتران من إعدادات التلفزيون");
        }
    }

    private void beginBluetoothSetup() {
        if (bluetoothAdapter == null) bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        if (bluetoothAdapter == null) {
            showMessage("هذا الهاتف لا يوفّر Bluetooth");
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            showMessage("فعّل Bluetooth ثم اضغط زر الاقتران مرة أخرى");
            return;
        }
        bluetoothSetupPending = true;
        bluetoothAdapter.getProfileProxy(this, this, BluetoothProfile.HID_DEVICE);
    }

    private void requestDiscoverableMode() {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            Intent intent = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            intent.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
            startActivityForResult(intent, REQUEST_DISCOVERABLE);
            showMessage("على التلفزيون: الإعدادات ← أجهزة التحكم والملحقات ← إضافة جهاز، واختر هذا الهاتف");
        });
    }

    private boolean hasBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}, REQUEST_BT_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BT_PERMISSIONS) {
            if (hasBluetoothPermissions()) {
                showMessage("اضغط اقتران Bluetooth مرة أخرى للمتابعة");
            } else {
                showMessage("لم تُمنح أذونات Bluetooth؛ بقي اتصال Wi-Fi متاحًا");
            }
        }
    }

    @Override
    public void onServiceConnected(int profile, BluetoothProfile proxy) {
        if (profile != BluetoothProfile.HID_DEVICE || !(proxy instanceof BluetoothHidDevice)) return;
        hidDevice = (BluetoothHidDevice) proxy;
        BluetoothHidDeviceAppSdpSettings settings = new BluetoothHidDeviceAppSdpSettings(
                "TCL C645 Remote", "ريموت Bluetooth لشاشة TCL Google TV", "BandarNet",
                BluetoothHidDevice.SUBCLASS2_REMOTE_CONTROL, HID_REPORT_DESCRIPTOR);
        hidDevice.registerApp(settings, null, null, btExecutor, hidCallback);
    }

    @Override
    public void onServiceDisconnected(int profile) {
        if (profile == BluetoothProfile.HID_DEVICE) {
            hidDevice = null;
            bluetoothAppRegistered = false;
            connectedHost = null;
            refreshStatus();
        }
    }

    private String sendBluetoothCommand(String command) {
        if (hidDevice == null || connectedHost == null) return errorJson("اقرن الهاتف بالتلفزيون عبر Bluetooth أولًا");
        int key = keyboardUsage(command);
        int consumer = consumerUsage(command);
        if (key == 0 && consumer == 0) {
            return errorJson("هذا الاختصار يحتاج اتصال Wi-Fi؛ Bluetooth يدعم أزرار التحكم الأساسية فقط");
        }
        byte reportId = key != 0 ? (byte) 1 : (byte) 2;
        byte[] pressed = key != 0
                ? new byte[]{0, 0, (byte) key, 0, 0, 0, 0, 0}
                : new byte[]{(byte) (consumer & 0xFF), (byte) ((consumer >> 8) & 0xFF)};
        byte[] released = key != 0 ? new byte[8] : new byte[2];
        try {
            if (!hidDevice.sendReport(connectedHost, reportId, pressed)) return errorJson("تعذر إرسال إشارة Bluetooth");
            mainHandler.postDelayed(() -> {
                if (hidDevice != null && connectedHost != null) {
                    hidDevice.sendReport(connectedHost, reportId, released);
                }
            }, 75);
            return statusJson("sent", "أُرسل الأمر عبر Bluetooth");
        } catch (SecurityException exception) {
            return errorJson("أعد منح إذن Bluetooth للتطبيق");
        }
    }

    private int keyboardUsage(String command) {
        switch (command) {
            case "up": return 0x52;
            case "down": return 0x51;
            case "left": return 0x50;
            case "right": return 0x4F;
            case "ok": return 0x28;
            case "back": return 0x29;
            case "home": return 0x4A;
            case "options": return 0x65;
            default: return 0;
        }
    }

    private int consumerUsage(String command) {
        switch (command) {
            case "mute": return 0x00E2;
            case "volume_up": return 0x00E9;
            case "volume_down": return 0x00EA;
            case "power": return 0x0030;
            case "channel_up": return 0x009C;
            case "channel_down": return 0x009D;
            default: return 0;
        }
    }

    private void refreshStatus() {
        if (webView == null) return;
        mainHandler.post(() -> webView.evaluateJavascript(
                "if(window.nativeRemoteStatus){window.nativeRemoteStatus(" + JSONObject.quote(wifiConnected ? "Wi-Fi" : (connectedHost != null ? "Bluetooth" : "غير متصل")) + ");}", null));
    }

    private void showMessage(String message) {
        mainHandler.post(() -> {
            if (webView != null) webView.evaluateJavascript("if(window.nativeRemoteNote){window.nativeRemoteNote(" + JSONObject.quote(message) + ");}", null);
        });
    }

    private String statusJson(String type, String message) {
        try {
            JSONObject object = new JSONObject();
            object.put("type", type);
            object.put("message", message);
            return object.toString();
        } catch (Exception ignored) {
            return "{\"type\":\"error\",\"message\":\"تعذر تكوين الاستجابة\"}";
        }
    }

    private String errorJson(String message) { return statusJson("error", message); }

    private static byte[] hex(String source) {
        String[] parts = source.trim().split("\\s+");
        byte[] result = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) result[i] = (byte) Integer.parseInt(parts[i], 16);
        return result;
    }

    private String safeMessage(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.trim().isEmpty()) return exception.getClass().getSimpleName();
        return message.replace('\n', ' ').replace('\r', ' ');
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_DISCOVERABLE && resultCode <= 0) {
            showMessage("لم يصبح الهاتف ظاهرًا. يمكنك إعادة طلب الاقتران عبر Bluetooth");
        }
    }

    @Override
    protected void onDestroy() {
        if (hidDevice != null) {
            try { hidDevice.unregisterApp(); } catch (Exception ignored) { }
            try { bluetoothAdapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hidDevice); } catch (Exception ignored) { }
        }
        super.onDestroy();
    }
}
