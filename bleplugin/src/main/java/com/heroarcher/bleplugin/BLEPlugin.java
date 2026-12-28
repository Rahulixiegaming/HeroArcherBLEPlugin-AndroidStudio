package com.heroarcher.bleplugin;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

/**
 * Android BLE plugin for the ESYNC / HERO distance device.
 * Unity callback contract: GameObject.OnBLEEvent(string json).
 * Vendor protocol UUIDs and command/notification payloads are intentionally unchanged.
 */
public class BLEPlugin {
    private static final String TAG = "HeroArcherBLE";
    private static final int REQUEST_ENABLE_BLUETOOTH = 1002;
    private static final int MAX_CONNECTION_ATTEMPTS = 3;
    private static final long CONNECTION_BUDGET_MS = 30_000L;
    private static final long CONNECT_TIMEOUT_MS = 8_000L;
    private static final long DISCOVERY_TIMEOUT_MS = 5_000L;
    private static final long NOTIFICATION_TIMEOUT_MS = 5_000L;
    private static final long WRITE_TIMEOUT_MS = 10_000L;
    private static final long DISCONNECT_TIMEOUT_MS = 5_000L;
    private static final long PAIRING_TIMEOUT_MS = 60_000L;
    private static final long SCAN_TIMEOUT_MS = 20_000L;
    private static final long[] RETRY_DELAYS_MS = {1_000L, 2_000L};
    private static final String[] DEVICE_NAME_PREFIXES = {"TMD024_", "HERO_"};

    private static final UUID SERVICE_UUID = UUID.fromString("0000AAAA-0000-1000-8000-00805F9B34FB");
    private static final UUID WRITE_UUID = UUID.fromString("0000BBBB-0000-1000-8000-00805F9B34FB");
    private static final UUID NOTIFY_UUID = UUID.fromString("0000CCCC-0000-1000-8000-00805F9B34FB");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    private final Activity activity;
    private final BluetoothAdapter bluetoothAdapter;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> discoveredAddresses = new HashSet<>();
    private final Queue<byte[]> writeQueue = new ArrayDeque<>();

    private BluetoothLeScanner scanner;
    private BluetoothGatt bluetoothGatt;
    private GattSession activeSession;
    private BluetoothDevice targetDevice;
    private BluetoothDevice pendingBondDevice;
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic notifyCharacteristic;

    private boolean scanning;
    private boolean notificationsEnabled;
    private boolean writeInProgress;
    private boolean bondReceiverRegistered;
    private boolean adapterReceiverRegistered;
    private boolean userDisconnecting;
    private boolean released;
    private boolean scanWhenBluetoothOn;
    private boolean enablePromptShowing;
    private int connectionAttempt;
    private long connectionDeadline;
    private Runnable retryRunnable;
    private String unityCallbackObject = "BLEManager";

    private final Runnable scanTimeout = () -> {
        if (scanning) {
            stopScanInternal();
            sendUnityEvent("OnBLEScanTimeout", payload());
        }
    };
    private final Runnable pairingTimeout = () -> {
        if (pendingBondDevice != null) {
            pendingBondDevice = null;
            unregisterBondReceiver();
            emitError("PAIRING_TIMEOUT", "Device pairing was not completed.");
            sendConnectionFailed("PAIRING_TIMEOUT", "Pairing timed out.", 0);
        }
    };
    private final Runnable bluetoothPromptReset = () -> enablePromptShowing = false;
    private final Runnable connectionBudgetTimeout = () -> {
        if (activeSession != null || connectionAttempt > 0) {
            finishConnectionFailure("CONNECTION_BUDGET_EXPIRED", "The connection recovery time limit was reached.");
        }
    };
    private final Runnable disconnectTimeout = () -> {
        if (userDisconnecting && bluetoothGatt != null) {
            Log.w(TAG, "Disconnect callback timed out; forcing GATT cleanup.");
            closeCurrentGatt();
            userDisconnecting = false;
            sendUnityEvent("OnBLEDisconnected", payload());
        }
    };
    private final Runnable writeTimeout = () -> {
        if (writeInProgress) {
            writeInProgress = false;
            writeQueue.clear();
            emitError("COMMAND_WRITE_TIMEOUT", "BLE command write timed out.");
            // A timed-out GATT write leaves operation state uncertain; reset the connection.
            failCurrentAttempt("COMMAND_WRITE_TIMEOUT", "BLE command write timed out.", -1);
        }
    };

    public BLEPlugin(Activity activity) {
        if (activity == null) throw new IllegalArgumentException("Activity cannot be null");
        this.activity = activity;
        BluetoothManager manager = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
        bluetoothAdapter = manager != null ? manager.getAdapter() : null;
        registerAdapterReceiver();
    }

    public void setUnityCallbackObject(String gameObjectName) {
        if (gameObjectName != null && !gameObjectName.trim().isEmpty()) unityCallbackObject = gameObjectName;
    }

    private void sendUnityEvent(String eventName, JSONObject data) {
        JSONObject message = data != null ? data : new JSONObject();
        try { message.put("event", eventName); } catch (JSONException e) { Log.e(TAG, "Event JSON error", e); }
        String json = message.toString();
        try {
            Class<?> unityPlayer = Class.forName("com.unity3d.player.UnityPlayer");
            Method method = unityPlayer.getMethod("UnitySendMessage", String.class, String.class, String.class);
            method.invoke(null, unityCallbackObject, "OnBLEEvent", json);
        } catch (Exception e) {
            Log.d(TAG, "Unity callback unavailable: " + json);
        }
    }

    private JSONObject payload() { return new JSONObject(); }

    // ---------------------------------------------------------------------
    // Permissions and Bluetooth adapter
    // ---------------------------------------------------------------------
    public boolean isBluetoothAvailable() { return bluetoothAdapter != null; }

    @SuppressLint("MissingPermission")
    public boolean isBluetoothEnabled() {
        if (bluetoothAdapter == null || !hasConnectPermission()) return false;
        try { return bluetoothAdapter.isEnabled(); }
        catch (SecurityException e) { Log.e(TAG, "Bluetooth state permission denied", e); return false; }
    }

    public boolean hasRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return activity.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasConnectPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    // Runtime permissions are requested by Unity. This class only checks them.

    private void registerAdapterReceiver() {
        if (adapterReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(adapterStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(adapterStateReceiver, filter);
        }
        adapterReceiverRegistered = true;
    }

    private void unregisterAdapterReceiver() {
        if (!adapterReceiverRegistered) return;
        try { activity.unregisterReceiver(adapterStateReceiver); } catch (IllegalArgumentException ignored) { }
        adapterReceiverRegistered = false;
    }

    private final BroadcastReceiver adapterStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                enablePromptShowing = false;
                handler.removeCallbacks(bluetoothPromptReset);
            }
            JSONObject data = payload();
            try { data.put("state", state); } catch (JSONException ignored) { }
            sendUnityEvent("OnBLEBluetoothStateChanged", data);

            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                scanWhenBluetoothOn = scanning || activeSession != null || bluetoothGatt != null
                        || pendingBondDevice != null || scanWhenBluetoothOn;
                stopScanInternal();
                handler.removeCallbacks(pairingTimeout);
                pendingBondDevice = null;
                unregisterBondReceiver();
                cancelConnectionTimers();
                closeCurrentGatt();
                clearGattState();
                userDisconnecting = false;
                sendUnityEvent("OnBLEDisconnected", payload());
            } else if (state == BluetoothAdapter.STATE_ON && scanWhenBluetoothOn && !released) {
                scanWhenBluetoothOn = false;
                handler.postDelayed(() -> startScan(), 300L);
            }
        }
    };

    private void requestBluetoothEnable() {
        if (enablePromptShowing || released) return;

        // Android 12+ requires BLUETOOTH_CONNECT.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {

            emitError("PERMISSION_REQUIRED",
                    "Bluetooth Connect permission is required.");

            return;
        }

        try {
            enablePromptShowing = true;

            Intent intent = new Intent(
                    BluetoothAdapter.ACTION_REQUEST_ENABLE
            );

            activity.startActivityForResult(
                    intent,
                    REQUEST_ENABLE_BLUETOOTH
            );

            handler.removeCallbacks(bluetoothPromptReset);
            handler.postDelayed(bluetoothPromptReset, 30_000L);

        } catch (SecurityException e) {
            enablePromptShowing = false;
            emitError("PERMISSION_REQUIRED", e.getMessage());

        } catch (Exception e) {
            enablePromptShowing = false;
            emitError("BLUETOOTH_ENABLE_PROMPT_FAILED", e.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // Scanning
    // ---------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    public boolean startScan() {
        if (released) return false;
        if (!isBluetoothAvailable()) { emitError("BLUETOOTH_UNAVAILABLE", "This device does not support Bluetooth."); return false; }
        if (!hasRequiredPermissions()) { emitError("PERMISSION_REQUIRED", "Bluetooth permissions have not been granted."); return false; }
        if (!isBluetoothEnabled()) {
            scanWhenBluetoothOn = true;
            emitError("BLUETOOTH_DISABLED", "Please enable Bluetooth to find your cycling device.");
            requestBluetoothEnable();
            return false;
        }
        if (scanning) return true;
        try {
            scanner = bluetoothAdapter.getBluetoothLeScanner();
            if (scanner == null) { emitError("SCANNER_UNAVAILABLE", "BLE scanner is unavailable."); return false; }
            discoveredAddresses.clear();
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            handler.removeCallbacks(scanTimeout);
            handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS);
            sendUnityEvent("OnBLEScanStarted", payload());
            return true;
        } catch (SecurityException e) {
            emitError("SCAN_PERMISSION_ERROR", e.getMessage());
        } catch (Exception e) {
            emitError("SCAN_START_FAILED", e.getMessage());
        }
        return false;
    }

    public void stopScan() { stopScanInternal(); }

    @SuppressLint("MissingPermission")
    private void stopScanInternal() {
        handler.removeCallbacks(scanTimeout);
        if (!scanning) return;
        try { if (scanner != null) scanner.stopScan(scanCallback); }
        catch (SecurityException e) { Log.w(TAG, "Permission denied while stopping scan", e); }
        finally {
            scanning = false;
            sendUnityEvent("OnBLEScanStopped", payload());
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null || !scanning) return;
            String name = result.getScanRecord() != null ? result.getScanRecord().getDeviceName() : null;
            try {
                if (name == null && hasConnectPermission()) name = result.getDevice().getName();
                boolean supported = false;
                if (name != null) for (String prefix : DEVICE_NAME_PREFIXES) if (name.startsWith(prefix)) { supported = true; break; }
                if (!supported) return;
                String address = result.getDevice().getAddress();
                if (address == null || !discoveredAddresses.add(address)) return;
                JSONObject data = payload();
                data.put("name", name); data.put("address", address); data.put("rssi", result.getRssi());
                sendUnityEvent("OnBLEDeviceFound", data);
            } catch (SecurityException e) { Log.e(TAG, "Scan result permission error", e); }
            catch (JSONException e) { Log.e(TAG, "Scan result JSON error", e); }
        }
        @Override public void onScanFailed(int errorCode) {
            scanning = false; handler.removeCallbacks(scanTimeout);
            JSONObject data = payload();
            try { data.put("code", errorCode); } catch (JSONException ignored) { }
            sendUnityEvent("OnBLEScanFailed", data);
        }
    };

    // ---------------------------------------------------------------------
    // Pairing and connection retry manager
    // ---------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    public boolean connect(String deviceAddress) {
        if (released) return false;
        if (!hasRequiredPermissions()) { emitError("PERMISSION_REQUIRED", "Bluetooth permissions have not been granted."); return false; }
        if (bluetoothAdapter == null) { emitError("BLUETOOTH_UNAVAILABLE", "This device does not support Bluetooth."); return false; }
        if (!isBluetoothEnabled()) {
            scanWhenBluetoothOn = true;
            emitError("BLUETOOTH_DISABLED", "Please enable Bluetooth to find your cycling device.");
            requestBluetoothEnable();
            return false;
        }
        if (deviceAddress == null || deviceAddress.trim().isEmpty()) { emitError("INVALID_DEVICE_ADDRESS", "A device address is required."); return false; }
        stopScanInternal();
        cancelConnectionTimers();
        closeCurrentGatt();
        clearGattState();
        userDisconnecting = false;
        try {
            targetDevice = bluetoothAdapter.getRemoteDevice(deviceAddress);
            if (targetDevice.getBondState() == BluetoothDevice.BOND_BONDED) {
                beginConnectionCycle();
                return true;
            }
            pendingBondDevice = targetDevice;
            registerBondReceiver();
            handler.removeCallbacks(pairingTimeout);
            handler.postDelayed(pairingTimeout, PAIRING_TIMEOUT_MS);
            // Android owns the system pairing UI. If it requests a passkey, the user enters the vendor-documented 280266.
            if (targetDevice.getBondState() == BluetoothDevice.BOND_NONE && !targetDevice.createBond()) {
                handler.removeCallbacks(pairingTimeout);
                pendingBondDevice = null; unregisterBondReceiver();
                emitError("PAIRING_START_FAILED", "Android could not start BLE pairing.");
                sendConnectionFailed("PAIRING_START_FAILED", "Pairing could not be started.", 0);
                return false;
            }
            sendUnityEvent("OnBLEPairingStarted", payload());
            return true;
        } catch (IllegalArgumentException e) {
            emitError("INVALID_DEVICE_ADDRESS", e.getMessage()); return false;
        } catch (SecurityException e) {
            emitError("CONNECT_PERMISSION_ERROR", e.getMessage()); return false;
        }
    }

    private void registerBondReceiver() {
        if (bondReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) activity.registerReceiver(bondStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(bondStateReceiver, filter);
        bondReceiverRegistered = true;
    }

    private void unregisterBondReceiver() {
        if (!bondReceiverRegistered) return;
        try { activity.unregisterReceiver(bondStateReceiver); } catch (IllegalArgumentException ignored) { }
        bondReceiverRegistered = false;
    }

    private final BroadcastReceiver bondStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) return;
            BluetoothDevice device;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            else { //noinspection deprecation
                device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            }
            if (device == null || pendingBondDevice == null) return;
            try { if (!device.getAddress().equals(pendingBondDevice.getAddress())) return; }
            catch (SecurityException e) { Log.e(TAG, "Cannot read bonded device address", e); return; }
            int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            int previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
            if (state == BluetoothDevice.BOND_BONDED) {
                handler.removeCallbacks(pairingTimeout);
                BluetoothDevice paired = pendingBondDevice; pendingBondDevice = null; unregisterBondReceiver();
                sendUnityEvent("OnBLEPaired", payload());
                targetDevice = paired;
                beginConnectionCycle();
            } else if (state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING) {
                handler.removeCallbacks(pairingTimeout);
                pendingBondDevice = null; unregisterBondReceiver();
                emitError("PAIRING_FAILED", "BLE device pairing was cancelled or failed.");
                sendConnectionFailed("PAIRING_FAILED", "Pairing was cancelled or failed.", 0);
            }
        }
    };

    private void beginConnectionCycle() {
        if (targetDevice == null || released) return;
        cancelConnectionTimers();
        connectionAttempt = 0;
        connectionDeadline = SystemClock.elapsedRealtime() + CONNECTION_BUDGET_MS;
        userDisconnecting = false;
        handler.removeCallbacks(connectionBudgetTimeout);
        handler.postDelayed(connectionBudgetTimeout, CONNECTION_BUDGET_MS);
        attemptConnection();
    }

    @SuppressLint("MissingPermission")
    private void attemptConnection() {
        retryRunnable = null;
        if (released || userDisconnecting || targetDevice == null) return;
        if (!hasRequiredPermissions() || !isBluetoothEnabled()) {
            finishConnectionFailure("BLUETOOTH_UNAVAILABLE", "Bluetooth is unavailable or permission was lost.");
            return;
        }
        if (connectionAttempt >= MAX_CONNECTION_ATTEMPTS || SystemClock.elapsedRealtime() >= connectionDeadline) {
            finishConnectionFailure("CONNECTION_RETRIES_EXHAUSTED", "Could not connect after three attempts.");
            return;
        }
        connectionAttempt++;
        clearGattState();
        closeCurrentGatt();
        sendRetryOrConnectingEvent();
        GattSession session = new GattSession(connectionAttempt);
        activeSession = session;
        try {
            BluetoothGatt created;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) created = targetDevice.connectGatt(activity, false, session.callback, BluetoothDevice.TRANSPORT_LE);
            else created = targetDevice.connectGatt(activity, false, session.callback);
            session.gatt = created;
            bluetoothGatt = created;
            if (created == null) {
                failAttempt(session, "GATT_CONNECTION_FAILED", "Android could not create a GATT connection.", -1);
                return;
            }
            scheduleStageTimeout(session, "GATT_CONNECTION_TIMEOUT", "Timed out connecting to the BLE device.", CONNECT_TIMEOUT_MS);
        } catch (SecurityException e) {
            failAttempt(session, "CONNECT_PERMISSION_ERROR", e.getMessage(), -1);
        } catch (Exception e) {
            failAttempt(session, "GATT_CONNECTION_FAILED", e.getMessage(), -1);
        }
    }

    private void sendRetryOrConnectingEvent() {
        JSONObject data = payload();
        try { data.put("attempt", connectionAttempt); data.put("maxAttempts", MAX_CONNECTION_ATTEMPTS); }
        catch (JSONException ignored) { }
        if (connectionAttempt == 1) sendUnityEvent("OnBLEConnecting", data);
        else sendUnityEvent("OnBLEConnectionRetry", data);
    }

    private final class GattSession {
        final int attempt;
        BluetoothGatt gatt;
        Runnable stageTimeout;
        GattSession(int attempt) {
            this.attempt = attempt;
            this.callback = new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt callbackGatt, int status, int newState) {
                    handler.post(() -> handleConnectionStateChange(GattSession.this, callbackGatt, status, newState));
                }
                @Override public void onServicesDiscovered(BluetoothGatt callbackGatt, int status) {
                    handler.post(() -> handleServicesDiscovered(GattSession.this, callbackGatt, status));
                }
                @Override public void onDescriptorWrite(BluetoothGatt callbackGatt, BluetoothGattDescriptor descriptor, int status) {
                    handler.post(() -> handleDescriptorWrite(GattSession.this, callbackGatt, descriptor, status));
                }
                @Override public void onCharacteristicWrite(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, int status) {
                    handler.post(() -> handleCharacteristicWrite(GattSession.this, callbackGatt, characteristic, status));
                }
                @Override public void onCharacteristicChanged(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic) {
                    byte[] value = characteristic.getValue();
                    handler.post(() -> { if (isCurrent(GattSession.this, callbackGatt) && NOTIFY_UUID.equals(characteristic.getUuid())) handleNotification(value); });
                }
                @Override public void onCharacteristicChanged(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic, byte[] value) {
                    byte[] copy = value != null ? value.clone() : null;
                    handler.post(() -> { if (isCurrent(GattSession.this, callbackGatt) && NOTIFY_UUID.equals(characteristic.getUuid())) handleNotification(copy); });
                }
            };
        }
        final BluetoothGattCallback callback;
    }

    private boolean isCurrent(GattSession session, BluetoothGatt gatt) {
        return !released && activeSession == session && session.gatt == gatt && bluetoothGatt == gatt;
    }

    private void scheduleStageTimeout(GattSession session, String code, String message, long timeoutMs) {
        cancelStageTimeout(session);
        long remaining = Math.max(1L, connectionDeadline - SystemClock.elapsedRealtime());
        long effectiveTimeout = Math.min(timeoutMs, remaining);
        session.stageTimeout = () -> { if (activeSession == session) failAttempt(session, code, message, -1); };
        handler.postDelayed(session.stageTimeout, effectiveTimeout);
    }

    private void cancelStageTimeout(GattSession session) {
        if (session != null && session.stageTimeout != null) {
            handler.removeCallbacks(session.stageTimeout);
            session.stageTimeout = null;
        }
    }

    private void handleConnectionStateChange(GattSession session, BluetoothGatt gatt, int status, int newState) {
        if (!isCurrent(session, gatt)) { closeGattQuietly(gatt); return; }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failAttempt(session, "GATT_CONNECTION_ERROR", "GATT connection failed.", status);
            return;
        }
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            sendUnityEvent("OnBLEConnected", payload());
            scheduleStageTimeout(session, "SERVICE_DISCOVERY_TIMEOUT", "Timed out discovering BLE services.", DISCOVERY_TIMEOUT_MS);
            try {
                if (!gatt.discoverServices()) failAttempt(session, "SERVICE_DISCOVERY_START_FAILED", "Could not start GATT service discovery.", -1);
            } catch (SecurityException e) { failAttempt(session, "GATT_PERMISSION_ERROR", e.getMessage(), -1); }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            if (userDisconnecting) {
                cancelStageTimeout(session);
                closeGattInstance(gatt);
                userDisconnecting = false;
                clearGattState();
                handler.removeCallbacks(disconnectTimeout);
                sendUnityEvent("OnBLEDisconnected", payload());
            } else {
                failAttempt(session, "GATT_DISCONNECTED", "The BLE device disconnected during setup.", status);
            }
        }
    }

    private void handleServicesDiscovered(GattSession session, BluetoothGatt gatt, int status) {
        if (!isCurrent(session, gatt)) return;
        cancelStageTimeout(session);
        if (status != BluetoothGatt.GATT_SUCCESS) { failAttempt(session, "SERVICE_DISCOVERY_FAILED", "BLE service discovery failed.", status); return; }
        BluetoothGattService service = gatt.getService(SERVICE_UUID);
        if (service == null) { failAttempt(session, "SERVICE_NOT_FOUND", "Required BLE service AAAA was not found.", -1); return; }
        writeCharacteristic = service.getCharacteristic(WRITE_UUID);
        notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID);
        if (writeCharacteristic == null || notifyCharacteristic == null) {
            failAttempt(session, "CHARACTERISTIC_NOT_FOUND", "Required BLE characteristics BBBB and/or CCCC were not found.", -1); return;
        }
        enableNotifications(session, gatt);
    }

    @SuppressLint("MissingPermission")
    private void enableNotifications(GattSession session, BluetoothGatt gatt) {
        if (notifyCharacteristic == null) { failAttempt(session, "NOTIFY_CHARACTERISTIC_MISSING", "Notify characteristic CCCC is missing.", -1); return; }
        try {
            if (!gatt.setCharacteristicNotification(notifyCharacteristic, true)) {
                failAttempt(session, "NOTIFICATION_SETUP_FAILED", "Android could not enable local notifications.", -1); return;
            }
            BluetoothGattDescriptor descriptor = notifyCharacteristic.getDescriptor(CCCD_UUID);
            if (descriptor == null) { failAttempt(session, "CCCD_NOT_FOUND", "Client Characteristic Configuration descriptor was not found.", -1); return; }
            scheduleStageTimeout(session, "NOTIFICATION_SUBSCRIPTION_TIMEOUT", "Timed out enabling device notifications.", NOTIFICATION_TIMEOUT_MS);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                if (result != BluetoothStatusCodes.SUCCESS) failAttempt(session, "NOTIFICATION_DESCRIPTOR_WRITE_FAILED", "Could not write notification descriptor. Status: " + result, result);
            } else {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                if (!gatt.writeDescriptor(descriptor)) failAttempt(session, "NOTIFICATION_DESCRIPTOR_WRITE_FAILED", "Could not write notification descriptor.", -1);
            }
        } catch (SecurityException e) { failAttempt(session, "GATT_PERMISSION_ERROR", e.getMessage(), -1); }
    }

    private void handleDescriptorWrite(GattSession session, BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        if (!isCurrent(session, gatt) || descriptor == null || !CCCD_UUID.equals(descriptor.getUuid())) return;
        cancelStageTimeout(session);
        if (status != BluetoothGatt.GATT_SUCCESS) { failAttempt(session, "NOTIFICATION_SUBSCRIPTION_FAILED", "Device notification subscription failed.", status); return; }
        notificationsEnabled = true;
        handler.removeCallbacks(connectionBudgetTimeout);
        sendUnityEvent("OnBLENotificationsEnabled", payload());
        JSONObject data = payload();
        try { data.put("attempt", session.attempt); } catch (JSONException ignored) { }
        sendUnityEvent("OnBLEReady", data);
    }

    private void failAttempt(GattSession session, String code, String message, int status) {
        if (session == null || activeSession != session || userDisconnecting) return;
        cancelStageTimeout(session);
        Log.w(TAG, code + ": " + message + (status >= 0 ? " (status " + status + ")" : ""));
        closeGattInstance(session.gatt);
        if (activeSession == session) activeSession = null;
        clearGattState();
        if (connectionAttempt < MAX_CONNECTION_ATTEMPTS && SystemClock.elapsedRealtime() < connectionDeadline) {
            long delay = RETRY_DELAYS_MS[Math.min(connectionAttempt - 1, RETRY_DELAYS_MS.length - 1)];
            if (SystemClock.elapsedRealtime() + delay < connectionDeadline) {
                retryRunnable = this::attemptConnection;
                handler.postDelayed(retryRunnable, delay);
                return;
            }
        }
        finishConnectionFailure(code, message);
    }

    private void failCurrentAttempt(String code, String message, int status) {
        GattSession session = activeSession;
        if (session != null) failAttempt(session, code, message, status);
        else finishConnectionFailure(code, message);
    }

    private void finishConnectionFailure(String code, String message) {
        cancelConnectionTimers();
        closeCurrentGatt();
        clearGattState();
        targetDevice = null;
        userDisconnecting = false;
        sendConnectionFailed(code, message, connectionAttempt);
        sendUnityEvent("OnBLEDisconnected", payload());
    }

    private void sendConnectionFailed(String code, String message, int attempts) {
        JSONObject data = payload();
        try { data.put("code", code); data.put("message", message != null ? message : ""); data.put("attempts", attempts); data.put("maxAttempts", MAX_CONNECTION_ATTEMPTS); }
        catch (JSONException ignored) { }
        sendUnityEvent("OnBLEConnectionFailed", data);
    }

    private void emitGattOrError(String code, String message, int status) {
        JSONObject data = payload();
        try { data.put("code", code); data.put("message", message != null ? message : ""); if (status >= 0) data.put("status", status); }
        catch (JSONException ignored) { }
        Log.e(TAG, code + ": " + message + (status >= 0 ? " (status " + status + ")" : ""));
        sendUnityEvent("OnBLEError", data);
    }

    // ---------------------------------------------------------------------
    // Commands and notifications
    // ---------------------------------------------------------------------
    public boolean sendCommand(String command) {
        if (!notificationsEnabled || bluetoothGatt == null || writeCharacteristic == null || activeSession == null) {
            emitError("BLE_NOT_READY", "Connect to the device and enable notifications before sending commands."); return false;
        }
        if (command == null || command.trim().isEmpty()) { emitError("INVALID_COMMAND", "Command cannot be null or empty."); return false; }
        synchronized (writeQueue) { writeQueue.add(command.trim().getBytes(StandardCharsets.UTF_8)); }
        if (!writeInProgress) writeNextCommand();
        return true;
    }

    @SuppressLint("MissingPermission")
    private void writeNextCommand() {
        if (writeInProgress || !notificationsEnabled || bluetoothGatt == null || writeCharacteristic == null) return;
        byte[] command;
        synchronized (writeQueue) { command = writeQueue.poll(); }
        if (command == null) return;
        try {
            int properties = writeCharacteristic.getProperties();
            int writeType;
            if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            else if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            else { emitError("WRITE_NOT_SUPPORTED", "Characteristic BBBB does not support writing."); clearWriteQueue(); return; }
            boolean started;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = bluetoothGatt.writeCharacteristic(writeCharacteristic, command, writeType);
                started = result == BluetoothStatusCodes.SUCCESS;
                if (!started) emitError("COMMAND_WRITE_START_FAILED", "Android could not start characteristic write. Status: " + result);
            } else {
                writeCharacteristic.setWriteType(writeType);
                writeCharacteristic.setValue(command);
                started = bluetoothGatt.writeCharacteristic(writeCharacteristic);
                if (!started) emitError("COMMAND_WRITE_START_FAILED", "Android could not start characteristic write.");
            }
            if (!started) { clearWriteQueue(); return; }
            writeInProgress = true;
            handler.removeCallbacks(writeTimeout);
            handler.postDelayed(writeTimeout, WRITE_TIMEOUT_MS);
        } catch (SecurityException e) { emitError("GATT_PERMISSION_ERROR", e.getMessage()); clearWriteQueue(); }
    }

    private void handleCharacteristicWrite(GattSession session, BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        if (!isCurrent(session, gatt) || characteristic == null || !WRITE_UUID.equals(characteristic.getUuid())) return;
        handler.removeCallbacks(writeTimeout);
        writeInProgress = false;
        if (status == BluetoothGatt.GATT_SUCCESS) {
            sendUnityEvent("OnBLECommandSent", payload());
            writeNextCommand();
        } else {
            emitGattOrError("COMMAND_WRITE_FAILED", "BLE command write failed.", status);
            clearWriteQueue();
            // Do not automatically repeat a command whose device-side execution is uncertain.
            failAttempt(session, "COMMAND_WRITE_FAILED", "BLE command write failed.", status);
        }
    }

    private void clearWriteQueue() { synchronized (writeQueue) { writeQueue.clear(); } writeInProgress = false; handler.removeCallbacks(writeTimeout); }

    private void handleNotification(byte[] value) {
        if (value == null || value.length == 0) return;
        JSONObject data = payload();
        try { data.put("data", new String(value, StandardCharsets.UTF_8)); }
        catch (JSONException ignored) { }
        // Preserve each vendor notification exactly as received; no invented packet framing.
        sendUnityEvent("OnBLENotification", data);
    }

    // ---------------------------------------------------------------------
    // Disconnect and cleanup
    // ---------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    public void disconnect() {
        userDisconnecting = true;
        stopScanInternal();
        scanWhenBluetoothOn = false;
        handler.removeCallbacks(pairingTimeout);
        unregisterBondReceiver();
        pendingBondDevice = null;
        targetDevice = null;
        cancelConnectionTimers();
        clearWriteQueue();
        if (bluetoothGatt == null) {
            targetDevice = null;
            clearGattState();
            userDisconnecting = false;
            sendUnityEvent("OnBLEDisconnected", payload());
            return;
        }
        try {
            bluetoothGatt.disconnect();
            handler.removeCallbacks(disconnectTimeout);
            handler.postDelayed(disconnectTimeout, DISCONNECT_TIMEOUT_MS);
        } catch (SecurityException e) {
            Log.e(TAG, "Permission denied while disconnecting", e);
            closeCurrentGatt(); userDisconnecting = false; clearGattState();
            sendUnityEvent("OnBLEDisconnected", payload());
        }
    }

    public void release() {
        released = true;
        stopScanInternal();
        scanWhenBluetoothOn = false;
        handler.removeCallbacks(pairingTimeout);
        handler.removeCallbacks(bluetoothPromptReset);
        handler.removeCallbacks(disconnectTimeout);
        cancelConnectionTimers();
        clearWriteQueue();
        unregisterBondReceiver();
        unregisterAdapterReceiver();
        pendingBondDevice = null; targetDevice = null;
        closeCurrentGatt(); clearGattState();
    }

    private void cancelConnectionTimers() {
        handler.removeCallbacks(connectionBudgetTimeout);
        if (retryRunnable != null) {
            handler.removeCallbacks(retryRunnable);
            retryRunnable = null;
        }
        if (activeSession != null) cancelStageTimeout(activeSession);
        handler.removeCallbacks(disconnectTimeout);
        handler.removeCallbacks(writeTimeout);
    }

    private void clearGattState() {
        notificationsEnabled = false;
        writeCharacteristic = null;
        notifyCharacteristic = null;
        clearWriteQueue();
    }

    private void closeCurrentGatt() {
        BluetoothGatt current = bluetoothGatt;
        if (current != null) closeGattInstance(current);
        activeSession = null;
    }

    private void closeGattInstance(BluetoothGatt gatt) {
        if (gatt == null) return;
        closeGattQuietly(gatt);
        if (bluetoothGatt == gatt) bluetoothGatt = null;
        if (activeSession != null && activeSession.gatt == gatt) activeSession = null;
    }

    private void closeGattQuietly(BluetoothGatt gatt) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hasConnectPermission()) gatt.close();
        } catch (SecurityException e) { Log.w(TAG, "GATT close permission error", e); }
    }

    // ---------------------------------------------------------------------
    // Error helpers
    // ---------------------------------------------------------------------
    private void emitError(String code, String message) {
        JSONObject data = payload();
        try { data.put("code", code); data.put("message", message != null ? message : ""); }
        catch (JSONException ignored) { }
        Log.e(TAG, code + ": " + message);
        sendUnityEvent("OnBLEError", data);
    }
}
