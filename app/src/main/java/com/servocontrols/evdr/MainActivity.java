package com.servocontrols.evdr;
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
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import org.json.JSONException;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

/**
 * Hosts the WebView-based UI and exposes the native Android BLE operations that
 * the JavaScript layer calls through the AndroidBLE bridge.
 */
public class MainActivity extends AppCompatActivity {
    // BLE service and characteristic UUIDs shared with the EVDR device firmware.
    private static final int PERMISSION_REQUEST_CODE = 1001;
    private static final UUID SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    private static final UUID LIVE_UUID = UUID.fromString("0000ffe4-0000-1000-8000-00805f9b34fb");
    private static final UUID CONFIG_UUID = UUID.fromString("0000ffe5-0000-1000-8000-00805f9b34fb");
    private static final UUID ADV_UUID = UUID.fromString("0000ffe6-0000-1000-8000-00805f9b34fb");
    private static final UUID CLIENT_CHARACTERISTIC_CONFIG_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private BluetoothManager bluetoothManager;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bluetoothLeScanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic liveCharacteristic;
    private BluetoothGattCharacteristic configCharacteristic;
    private BluetoothGattCharacteristic advancedCharacteristic;
    private final Map<String, BluetoothDevice> discoveredDevices = new HashMap<>();
    private final Queue<BluetoothGattDescriptor> pendingDescriptorWrites = new ArrayDeque<>();
    private WebView webView;
    private boolean isScanning = false;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        initializeBluetoothStack();
        setupWebView();
    }

    /**
     * Cache the Bluetooth manager/adapter/scanner once when the activity starts.
     */
    private void initializeBluetoothStack() {
        bluetoothManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager != null) {
            bluetoothAdapter = bluetoothManager.getAdapter();
            if (bluetoothAdapter != null) {
                bluetoothLeScanner = bluetoothAdapter.getBluetoothLeScanner();
            }
        }
    }

    /**
     * Load the WebView shell and register the bridge consumed by index.html.
     */
    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void setupWebView() {
        webView = findViewById(R.id.webview);
        WebSettings webSettings = webView.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setAllowFileAccess(true);
        webSettings.setLoadsImagesAutomatically(true);
        webSettings.setUseWideViewPort(true);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new NativeBleBridge(), "AndroidBLE");
        webView.loadUrl("file:///android_asset/www/index.html");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        closeGattConnection();
        stopScan();
    }

    // -----------------------------------------------------------------------
    // Permission and JS bridge helpers
    // -----------------------------------------------------------------------

    private boolean hasBluetoothPermissions() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                || ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestBluetoothPermissions() {
        ActivityCompat.requestPermissions(this,
                new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION},
                PERMISSION_REQUEST_CODE);
    }

    private void runJs(String script) {
        runOnUiThread(() -> webView.evaluateJavascript(script, null));
    }

    private void sendJsEvent(String functionName, String jsonPayload) {
        String escaped = jsonPayload.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r");
        runJs(functionName + "('" + escaped + "');");
    }

    private void sendStatus(String title, String message) {
        try {
            JSONObject object = new JSONObject();
            object.put("title", title);
            object.put("message", message);
            sendJsEvent("window.onNativeBleStatus", object.toString());
        } catch (JSONException ignored) {}
    }

    private void sendError(String message) {
        sendJsEvent("window.onNativeBleError", message);
    }

    // -----------------------------------------------------------------------
    // BLE utility helpers
    // -----------------------------------------------------------------------

    /**
     * Android requires descriptor writes to happen one at a time, so each
     * characteristic notification request is queued and flushed sequentially.
     */
    private void queueCharacteristicNotifications(@NonNull BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (characteristic == null) return;
        gatt.setCharacteristicNotification(characteristic, true);
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID);
        if (descriptor != null) {
            descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            pendingDescriptorWrites.offer(descriptor);
        }
    }

    private void flushNextDescriptorWrite(@NonNull BluetoothGatt gatt) {
        BluetoothGattDescriptor descriptor = pendingDescriptorWrites.poll();
        if (descriptor != null) {
            gatt.writeDescriptor(descriptor);
        }
    }

    private void handleConfigPayload(String response) {
        if (response == null) return;
        if (response.contains("AUTH_SUCCESS")) {
            sendJsEvent("window.onNativeBleAuthSuccess", "");
        } else if (response.contains("AUTH_FAILED")) {
            sendJsEvent("window.onNativeBleAuthFailed", "Wrong password");
        } else if (response.startsWith("CFG:")) {
            sendJsEvent("window.onNativeBleConfiguration", response);
        } else if (response.startsWith("ERROR:")) {
            sendError(response);
        }
    }

    private void handleAdvancedPayload(String response) {
        if (response == null) return;
        if (response.startsWith("ADV:")) {
            sendJsEvent("window.onNativeBleAdvanced", response);
        } else if (response.startsWith("ERROR:")) {
            sendError(response);
        }
    }

    private void closeGattConnection() {
        if (bluetoothGatt != null) {
            bluetoothGatt.close();
            bluetoothGatt = null;
        }
        liveCharacteristic = null;
        configCharacteristic = null;
        advancedCharacteristic = null;
        pendingDescriptorWrites.clear();
    }

    private void stopScan() {
        if (bluetoothLeScanner != null && isScanning) {
            bluetoothLeScanner.stopScan(scanCallback);
            isScanning = false;
        }
    }

    // -----------------------------------------------------------------------
    // Android BLE callbacks
    // -----------------------------------------------------------------------

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) return;
            BluetoothDevice device = result.getDevice();
            String deviceName = device.getName();
            String deviceId = device.getAddress();
            if (deviceName == null || !deviceName.startsWith("SERVO_EVDR")) return;
            if (discoveredDevices.containsKey(deviceId)) return;
            discoveredDevices.put(deviceId, device);
            try {
                JSONObject deviceJson = new JSONObject();
                deviceJson.put("id", deviceId);
                deviceJson.put("name", deviceName);
                deviceJson.put("signal", result.getRssi());
                sendJsEvent("window.onNativeBleDevice", deviceJson.toString());
            } catch (JSONException e) {
                sendError("Failed to send device details to UI.");
            }
        }
        @Override
        public void onScanFailed(int errorCode) {
            isScanning = false;
            sendError("BLE scan failed with error code: " + errorCode);
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(@NonNull BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.requestMtu(512);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                sendJsEvent("window.onNativeBleDisconnected", "");
                closeGattConnection();
            }
        }

        @Override
        public void onMtuChanged(@NonNull BluetoothGatt gatt, int mtu, int status) {
            if (!gatt.discoverServices()) {
                sendError("Failed to discover BLE services.");
            }
        }

        @Override
        public void onServicesDiscovered(@NonNull BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                sendError("Service discovery failed: " + status);
                return;
            }
            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                sendError("EVDR BLE service not found.");
                return;
            }
            liveCharacteristic = service.getCharacteristic(LIVE_UUID);
            configCharacteristic = service.getCharacteristic(CONFIG_UUID);
            advancedCharacteristic = service.getCharacteristic(ADV_UUID);

            pendingDescriptorWrites.clear();
            queueCharacteristicNotifications(gatt, liveCharacteristic);
            queueCharacteristicNotifications(gatt, configCharacteristic);
            queueCharacteristicNotifications(gatt, advancedCharacteristic);
            flushNextDescriptorWrite(gatt);

            try {
                JSONObject connectedDevice = new JSONObject();
                connectedDevice.put("id", gatt.getDevice().getAddress());
                connectedDevice.put("name", gatt.getDevice().getName());
                sendJsEvent("window.onNativeBleConnected", connectedDevice.toString());
            } catch (JSONException e) {
                sendError("Failed to notify UI of connection.");
            }
        }

        @Override
        public void onCharacteristicChanged(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattCharacteristic characteristic) {
            String text = new String(characteristic.getValue(), StandardCharsets.UTF_8);
            if (characteristic.getUuid().equals(LIVE_UUID)) {
                sendJsEvent("window.onNativeBleNotification", text);
            } else if (characteristic.getUuid().equals(CONFIG_UUID)) {
                handleConfigPayload(text);
            } else if (characteristic.getUuid().equals(ADV_UUID)) {
                handleAdvancedPayload(text);
            }
        }

        @Override
        public void onCharacteristicRead(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattCharacteristic characteristic, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) return;
            if (characteristic.getUuid().equals(CONFIG_UUID)) {
                String response = new String(characteristic.getValue(), StandardCharsets.UTF_8);
                handleConfigPayload(response);
            } else if (characteristic.getUuid().equals(ADV_UUID)) {
                String response = new String(characteristic.getValue(), StandardCharsets.UTF_8);
                handleAdvancedPayload(response);
            }
        }

        @Override
        public void onCharacteristicWrite(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattCharacteristic characteristic, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                sendError("Characteristic write failed: " + status);
            }
        }

        @Override
        public void onDescriptorWrite(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattDescriptor descriptor, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                sendError("Failed to enable BLE notifications: " + status);
                pendingDescriptorWrites.clear();
                return;
            }
            flushNextDescriptorWrite(gatt);
        }
    };

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            for (int result : grantResults) {
                if (result != PackageManager.PERMISSION_GRANTED) {
                    sendError("BLE permissions required.");
                    return;
                }
            }
        }
    }

    /**
     * Methods in this bridge are called by the JavaScript UI inside index.html.
     * Each entry point jumps back to the UI thread before touching Android BLE APIs.
     */
    private class NativeBleBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return bluetoothAdapter != null && bluetoothAdapter.isEnabled();
        }

        @JavascriptInterface
        public void requestPermissions() {
            MainActivity.this.runOnUiThread(MainActivity.this::requestBluetoothPermissions);
        }

        @JavascriptInterface
        public void startScan() {
            MainActivity.this.runOnUiThread(() -> {
                if (!hasBluetoothPermissions()) {
                    requestBluetoothPermissions();
                    return;
                }
                if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
                    sendError("Bluetooth is disabled.");
                    return;
                }
                if (bluetoothLeScanner == null) {
                    bluetoothLeScanner = bluetoothAdapter.getBluetoothLeScanner();
                }
                stopScan();
                discoveredDevices.clear();
                isScanning = true;
                try {
                    bluetoothLeScanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback);
                } catch (Exception e) {
                    isScanning = false;
                    sendError("Scan error: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void connectDevice(String deviceId) {
            MainActivity.this.runOnUiThread(() -> {
                BluetoothDevice device = discoveredDevices.get(deviceId);
                if (device == null) {
                    sendError("Device not found.");
                    return;
                }
                closeGattConnection();
                bluetoothGatt = device.connectGatt(MainActivity.this, false, gattCallback);
            });
        }

        @JavascriptInterface
        public void disconnect() {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt != null) {
                    bluetoothGatt.disconnect();
                }
                closeGattConnection();
            });
        }

        @JavascriptInterface
        public void sendConfiguration(String payload) {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt == null || configCharacteristic == null) {
                    sendError("No configuration characteristic available.");
                    return;
                }
                configCharacteristic.setValue(payload.getBytes(StandardCharsets.UTF_8));
                bluetoothGatt.writeCharacteristic(configCharacteristic);
            });
        }

        @JavascriptInterface
        public void sendAdvanced(String payload) {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt == null || advancedCharacteristic == null) {
                    sendError("No advanced characteristic available.");
                    return;
                }
                advancedCharacteristic.setValue(payload.getBytes(StandardCharsets.UTF_8));
                bluetoothGatt.writeCharacteristic(advancedCharacteristic);
            });
        }

        @JavascriptInterface
        public void sendAuthentication(String password) {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt == null || configCharacteristic == null) {
                    sendError("No configuration characteristic available.");
                    return;
                }
                String authPayload = "AUTH:" + password;
                configCharacteristic.setValue(authPayload.getBytes(StandardCharsets.UTF_8));
                bluetoothGatt.writeCharacteristic(configCharacteristic);
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    if (bluetoothGatt != null && configCharacteristic != null) {
                        bluetoothGatt.readCharacteristic(configCharacteristic);
                    }
                }, 200);
            });
        }

        @JavascriptInterface
        public void requestConfiguration() {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt == null || configCharacteristic == null) {
                    sendError("No configuration characteristic available.");
                    return;
                }
                bluetoothGatt.readCharacteristic(configCharacteristic);
            });
        }

        @JavascriptInterface
        public void requestAdvanced() {
            MainActivity.this.runOnUiThread(() -> {
                if (bluetoothGatt == null || advancedCharacteristic == null) {
                    sendError("No advanced characteristic available.");
                    return;
                }
                bluetoothGatt.readCharacteristic(advancedCharacteristic);
            });
        }
    }
}
