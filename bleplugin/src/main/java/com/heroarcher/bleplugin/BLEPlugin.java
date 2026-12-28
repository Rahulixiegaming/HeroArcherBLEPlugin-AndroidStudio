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
 *
 * Unity callback contract:
 * Set a Unity GameObject name using setUnityCallbackObject().
 * The plugin calls its OnBLEEvent(string json) method.
 *
 * Vendor protocol:
 * Service        0000AAAA-0000-1000-8000-00805F9B34FB
 * Write          0000BBBB-0000-1000-8000-00805F9B34FB
 * Notify         0000CCCC-0000-1000-8000-00805F9B34FB
 */
public class BLEPlugin {

    private static final String TAG = "HeroArcherBLE";
    private static final int REQUEST_BLE_PERMISSIONS = 1001;
    private static final String[] DEVICE_NAME_PREFIXES = {"TMD024_", "HERO_"};

    private static final UUID SERVICE_UUID =
            UUID.fromString("0000AAAA-0000-1000-8000-00805F9B34FB");
    private static final UUID WRITE_UUID =
            UUID.fromString("0000BBBB-0000-1000-8000-00805F9B34FB");
    private static final UUID NOTIFY_UUID =
            UUID.fromString("0000CCCC-0000-1000-8000-00805F9B34FB");
    private static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    private final Activity activity;
    private final BluetoothAdapter bluetoothAdapter;

    private BluetoothLeScanner scanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothDevice pendingBondDevice;

    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic notifyCharacteristic;

    private boolean scanning;
    private boolean notificationsEnabled;
    private boolean writeInProgress;
    private boolean bondReceiverRegistered;

    private String unityCallbackObject = "BLEManager";
    private final Set<String> discoveredAddresses = new HashSet<>();
    private final Queue<byte[]> writeQueue = new ArrayDeque<>();

    public BLEPlugin(Activity activity) {
        if (activity == null) {
            throw new IllegalArgumentException("Activity cannot be null");
        }

        this.activity = activity;

        BluetoothManager manager =
                (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);

        bluetoothAdapter = manager != null ? manager.getAdapter() : null;
    }

    // -------------------------------------------------------------------------
    // Unity callback
    // -------------------------------------------------------------------------

    public void setUnityCallbackObject(String gameObjectName) {
        if (gameObjectName != null && !gameObjectName.trim().isEmpty()) {
            unityCallbackObject = gameObjectName;
        }
    }

    private void sendUnityEvent(String eventName, JSONObject payload) {
        JSONObject message = payload != null ? payload : new JSONObject();

        try {
            message.put("event", eventName);
        } catch (JSONException e) {
            Log.e(TAG, "Could not build Unity event", e);
        }

        String json = message.toString();

        try {
            Class<?> unityPlayer = Class.forName("com.unity3d.player.UnityPlayer");
            Method unitySendMessage = unityPlayer.getMethod(
                    "UnitySendMessage", String.class, String.class, String.class);

            unitySendMessage.invoke(
                    null, unityCallbackObject, "OnBLEEvent", json);

        } catch (Exception e) {
            // Expected when running the Android library in its standalone test app.
            Log.d(TAG, "Unity callback unavailable: " + json);
        }
    }

    private JSONObject payload() {
        return new JSONObject();
    }

    // -------------------------------------------------------------------------
    // Bluetooth state and permissions
    // -------------------------------------------------------------------------

    public boolean isBluetoothAvailable() {
        return bluetoothAdapter != null;
    }

    @SuppressLint("MissingPermission")
    public boolean isBluetoothEnabled() {
        if (bluetoothAdapter == null || !hasRequiredPermissionsForAdapter()) {
            // isEnabled() requires BLUETOOTH_CONNECT on Android 12+.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return false;
            }
        }

        try {
            return bluetoothAdapter != null && bluetoothAdapter.isEnabled();
        } catch (SecurityException e) {
            Log.e(TAG, "Bluetooth state permission denied", e);
            return false;
        }
    }

    private boolean hasRequiredPermissionsForAdapter() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean hasRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return activity.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                    && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }

        return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public void requestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            activity.requestPermissions(
                    new String[] {
                            Manifest.permission.BLUETOOTH_SCAN,
                            Manifest.permission.BLUETOOTH_CONNECT
                    },
                    REQUEST_BLE_PERMISSIONS);
        } else {
            activity.requestPermissions(
                    new String[] { Manifest.permission.ACCESS_FINE_LOCATION },
                    REQUEST_BLE_PERMISSIONS);
        }
    }

    // -------------------------------------------------------------------------
    // Scanning
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    public boolean startScan() {
        if (!isBluetoothAvailable()) {
            emitError("BLUETOOTH_UNAVAILABLE", "This device does not support Bluetooth.");
            return false;
        }

        if (!hasRequiredPermissions()) {
            emitError("PERMISSION_REQUIRED", "Bluetooth permissions have not been granted.");
            return false;
        }

        if (!isBluetoothEnabled()) {
            emitError("BLUETOOTH_DISABLED", "Please enable Bluetooth.");
            return false;
        }

        if (scanning) {
            return true;
        }

        scanner = bluetoothAdapter.getBluetoothLeScanner();
        if (scanner == null) {
            emitError("SCANNER_UNAVAILABLE", "BLE scanner is unavailable.");
            return false;
        }

        discoveredAddresses.clear();

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        try {
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            sendUnityEvent("OnBLEScanStarted", payload());
            return true;
        } catch (SecurityException e) {
            emitError("SCAN_PERMISSION_ERROR", e.getMessage());
            return false;
        } catch (Exception e) {
            emitError("SCAN_START_FAILED", e.getMessage());
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    public void stopScan() {
        if (!scanning || scanner == null) {
            return;
        }

        try {
            scanner.stopScan(scanCallback);
        } catch (SecurityException e) {
            Log.e(TAG, "Permission denied while stopping scan", e);
        } finally {
            scanning = false;
            sendUnityEvent("OnBLEScanStopped", payload());
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) {
                return;
            }

            String name = null;

            if (result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }

            try {
                if (name == null && hasConnectPermission()) {
                    name = result.getDevice().getName();
                }

                String address = result.getDevice().getAddress();

                // Accept both the prototype TMD024_ name and HERO_ device names.
                boolean supportedDevice = false;
                if (name != null) {
                    for (String prefix : DEVICE_NAME_PREFIXES) {
                        if (name.startsWith(prefix)) {
                            supportedDevice = true;
                            break;
                        }
                    }
                }

                if (!supportedDevice) {
                    return;
                }

                if (address == null || !discoveredAddresses.add(address)) {
                    return;
                }

                JSONObject data = payload();
                data.put("name", name);
                data.put("address", address);
                data.put("rssi", result.getRssi());

                sendUnityEvent("OnBLEDeviceFound", data);

            } catch (SecurityException e) {
                Log.e(TAG, "Permission denied while reading scan result", e);
            } catch (JSONException e) {
                Log.e(TAG, "Could not encode scan result", e);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;

            JSONObject data = payload();
            try {
                data.put("code", errorCode);
            } catch (JSONException ignored) { }

            sendUnityEvent("OnBLEScanFailed", data);
        }
    };

    private boolean hasConnectPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    // -------------------------------------------------------------------------
    // Pairing and GATT connection
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    public boolean connect(String deviceAddress) {
        if (!hasRequiredPermissions()) {
            emitError("PERMISSION_REQUIRED", "Bluetooth permissions have not been granted.");
            return false;
        }

        if (bluetoothAdapter == null || !isBluetoothEnabled()) {
            emitError("BLUETOOTH_DISABLED", "Bluetooth is unavailable or disabled.");
            return false;
        }

        if (deviceAddress == null || deviceAddress.trim().isEmpty()) {
            emitError("INVALID_DEVICE_ADDRESS", "A device address is required.");
            return false;
        }

        stopScan();
        closeCurrentGatt();

        try {
            BluetoothDevice device = bluetoothAdapter.getRemoteDevice(deviceAddress);

            if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                beginGattConnection(device);
                return true;
            }

            pendingBondDevice = device;
            registerBondReceiver();

            if (device.getBondState() == BluetoothDevice.BOND_NONE) {
                boolean started = device.createBond();
                if (!started) {
                    unregisterBondReceiver();
                    pendingBondDevice = null;
                    emitError("PAIRING_START_FAILED", "Android could not start BLE pairing.");
                    return false;
                }
            }

            sendUnityEvent("OnBLEPairingStarted", payload());
            // Android displays its system pairing/passkey UI. The user enters
            // the vendor-provided passkey 280226 if Android requests it.
            return true;

        } catch (IllegalArgumentException e) {
            emitError("INVALID_DEVICE_ADDRESS", e.getMessage());
            return false;
        } catch (SecurityException e) {
            emitError("CONNECT_PERMISSION_ERROR", e.getMessage());
            return false;
        }
    }

    private void registerBondReceiver() {
        if (bondReceiverRegistered) {
            return;
        }

        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(bondStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(bondStateReceiver, filter);
        }

        bondReceiverRegistered = true;
    }

    private void unregisterBondReceiver() {
        if (!bondReceiverRegistered) {
            return;
        }

        try {
            activity.unregisterReceiver(bondStateReceiver);
        } catch (IllegalArgumentException ignored) { }

        bondReceiverRegistered = false;
    }

    private final BroadcastReceiver bondStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }

            BluetoothDevice device;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            } else {
                //noinspection deprecation
                device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            }

            if (device == null || pendingBondDevice == null) {
                return;
            }

            if (!device.getAddress().equals(pendingBondDevice.getAddress())) {
                return;
            }

            int state = intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);

            int previousState = intent.getIntExtra(
                    BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);

            if (state == BluetoothDevice.BOND_BONDED) {
                BluetoothDevice bondedDevice = pendingBondDevice;
                pendingBondDevice = null;
                unregisterBondReceiver();
                sendUnityEvent("OnBLEPaired", payload());
                beginGattConnection(bondedDevice);

            } else if (state == BluetoothDevice.BOND_NONE
                    && previousState == BluetoothDevice.BOND_BONDING) {
                pendingBondDevice = null;
                unregisterBondReceiver();
                emitError("PAIRING_FAILED", "BLE device pairing was cancelled or failed.");
            }
        }
    };

    @SuppressLint("MissingPermission")
    private void beginGattConnection(BluetoothDevice device) {
        try {
            sendUnityEvent("OnBLEConnecting", payload());

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bluetoothGatt = device.connectGatt(
                        activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                bluetoothGatt = device.connectGatt(activity, false, gattCallback);
            }

            if (bluetoothGatt == null) {
                emitError("GATT_CONNECTION_FAILED", "Android could not create a GATT connection.");
            }
        } catch (SecurityException e) {
            emitError("CONNECT_PERMISSION_ERROR", e.getMessage());
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(
                BluetoothGatt gatt, int status, int newState) {

            if (status != BluetoothGatt.GATT_SUCCESS) {
                emitGattError("GATT_CONNECTION_ERROR", status);
                closeGattInstance(gatt);
                return;
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                sendUnityEvent("OnBLEConnected", payload());

                try {
                    boolean started = gatt.discoverServices();
                    if (!started) {
                        emitError("SERVICE_DISCOVERY_START_FAILED",
                                "Could not start GATT service discovery.");
                    }
                } catch (SecurityException e) {
                    emitError("GATT_PERMISSION_ERROR", e.getMessage());
                }

            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                notificationsEnabled = false;
                writeCharacteristic = null;
                notifyCharacteristic = null;
                writeQueue.clear();
                writeInProgress = false;

                sendUnityEvent("OnBLEDisconnected", payload());
                closeGattInstance(gatt);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                emitGattError("SERVICE_DISCOVERY_FAILED", status);
                return;
            }

            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                emitError("SERVICE_NOT_FOUND", "Required BLE service AAAA was not found.");
                return;
            }

            writeCharacteristic = service.getCharacteristic(WRITE_UUID);
            notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID);

            if (writeCharacteristic == null || notifyCharacteristic == null) {
                emitError("CHARACTERISTIC_NOT_FOUND",
                        "Required BLE characteristics BBBB and/or CCCC were not found.");
                return;
            }

            enableNotifications(gatt);
        }

        @Override
        public void onDescriptorWrite(
                BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (!CCCD_UUID.equals(descriptor.getUuid())) {
                return;
            }

            if (status == BluetoothGatt.GATT_SUCCESS) {
                notificationsEnabled = true;
                sendUnityEvent("OnBLENotificationsEnabled", payload());
                sendUnityEvent("OnBLEReady", payload());
            } else {
                emitGattError("NOTIFICATION_SUBSCRIPTION_FAILED", status);
            }
        }

        @Override
        public void onCharacteristicWrite(
                BluetoothGatt gatt,
                BluetoothGattCharacteristic characteristic,
                int status) {
            if (!WRITE_UUID.equals(characteristic.getUuid())) {
                return;
            }

            writeInProgress = false;

            if (status == BluetoothGatt.GATT_SUCCESS) {
                sendUnityEvent("OnBLECommandSent", payload());
                writeNextCommand();
            } else {
                emitGattError("COMMAND_WRITE_FAILED", status);
                writeQueue.clear();
            }
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (NOTIFY_UUID.equals(characteristic.getUuid())) {
                // Legacy callback for Android versions before API 33.
                byte[] value = characteristic.getValue();
                handleNotification(value);
            }
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt,
                BluetoothGattCharacteristic characteristic,
                byte[] value) {
            if (NOTIFY_UUID.equals(characteristic.getUuid())) {
                // API 33+ supplies the value directly.
                handleNotification(value);
            }
        }
    };

    // -------------------------------------------------------------------------
    // GATT service and notification setup
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private void enableNotifications(BluetoothGatt gatt) {
        if (notifyCharacteristic == null) {
            emitError("NOTIFY_CHARACTERISTIC_MISSING", "Notify characteristic CCCC is missing.");
            return;
        }

        try {
            boolean localEnabled = gatt.setCharacteristicNotification(
                    notifyCharacteristic, true);

            if (!localEnabled) {
                emitError("NOTIFICATION_SETUP_FAILED",
                        "Android could not enable local characteristic notifications.");
                return;
            }

            BluetoothGattDescriptor descriptor =
                    notifyCharacteristic.getDescriptor(CCCD_UUID);

            if (descriptor == null) {
                emitError("CCCD_NOT_FOUND",
                        "Client Characteristic Configuration descriptor was not found.");
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = gatt.writeDescriptor(
                        descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);

                if (result != BluetoothStatusCodes.SUCCESS) {
                    emitError("NOTIFICATION_DESCRIPTOR_WRITE_FAILED",
                            "Could not write notification descriptor. Status: " + result);
                }
            } else {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);

                if (!gatt.writeDescriptor(descriptor)) {
                    emitError("NOTIFICATION_DESCRIPTOR_WRITE_FAILED",
                            "Could not write notification descriptor.");
                }
            }

        } catch (SecurityException e) {
            emitError("GATT_PERMISSION_ERROR", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Commands and incoming notifications
    // -------------------------------------------------------------------------

    public synchronized boolean sendCommand(String command) {
        if (!notificationsEnabled || bluetoothGatt == null || writeCharacteristic == null) {
            emitError("BLE_NOT_READY",
                    "Connect to the device and enable notifications before sending commands.");
            return false;
        }

        if (command == null) {
            emitError("INVALID_COMMAND", "Command cannot be null.");
            return false;
        }

        String trimmed = command.trim();

        if (trimmed.isEmpty()) {
            emitError("INVALID_COMMAND_FORMAT", "Command cannot be empty.");
            return false;
        }

        writeQueue.add(trimmed.getBytes(StandardCharsets.UTF_8));

        if (!writeInProgress) {
            writeNextCommand();
        }

        return true;
    }

    @SuppressLint("MissingPermission")
    private synchronized void writeNextCommand() {
        if (writeInProgress || writeQueue.isEmpty()
                || bluetoothGatt == null || writeCharacteristic == null) {
            return;
        }

        byte[] command = writeQueue.poll();
        if (command == null) {
            return;
        }

        try {
            int properties = writeCharacteristic.getProperties();

            if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            } else if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                writeCharacteristic.setWriteType(
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            } else {
                emitError("WRITE_NOT_SUPPORTED",
                        "Characteristic BBBB does not support writing.");
                writeQueue.clear();
                return;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int result = bluetoothGatt.writeCharacteristic(
                        writeCharacteristic,
                        command,
                        writeCharacteristic.getWriteType());

                if (result != BluetoothStatusCodes.SUCCESS) {
                    emitError("COMMAND_WRITE_START_FAILED",
                            "Android could not start characteristic write. Status: " + result);
                    writeQueue.clear();
                    return;
                }
            } else {
                writeCharacteristic.setValue(command);

                if (!bluetoothGatt.writeCharacteristic(writeCharacteristic)) {
                    emitError("COMMAND_WRITE_START_FAILED",
                            "Android could not start characteristic write.");
                    writeQueue.clear();
                    return;
                }
            }

            writeInProgress = true;

        } catch (SecurityException e) {
            emitError("GATT_PERMISSION_ERROR", e.getMessage());
            writeQueue.clear();
        }
    }

    private void handleNotification(byte[] value) {
        if (value == null || value.length == 0) {
            return;
        }

        String text = new String(value, StandardCharsets.UTF_8);

        JSONObject data = payload();
        try {
            data.put("data", text);
        } catch (JSONException ignored) { }

        // Forward each BLE notification exactly as received. The vendor
        // document does not define a multi-packet framing/reassembly format.
        sendUnityEvent("OnBLENotification", data);
    }

    // -------------------------------------------------------------------------
    // Disconnect and cleanup
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    public void disconnect() {
        stopScan();
        unregisterBondReceiver();
        pendingBondDevice = null;

        if (bluetoothGatt != null) {
            try {
                bluetoothGatt.disconnect();
            } catch (SecurityException e) {
                Log.e(TAG, "Permission denied while disconnecting", e);
                closeCurrentGatt();
            }
        }
    }

    public void release() {
        stopScan();
        unregisterBondReceiver();
        pendingBondDevice = null;
        closeCurrentGatt();
    }

    private void closeCurrentGatt() {
        if (bluetoothGatt != null) {
            closeGattInstance(bluetoothGatt);
        }
    }

    private void closeGattInstance(BluetoothGatt gatt) {
        if (gatt == null) {
            return;
        }

        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                            == PackageManager.PERMISSION_GRANTED) {

                gatt.close();

            } else {
                Log.w(TAG, "Cannot close GATT: BLUETOOTH_CONNECT permission denied");
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Security exception while closing GATT", e);
        }

        if (bluetoothGatt == gatt) {
            bluetoothGatt = null;
            writeCharacteristic = null;
            notifyCharacteristic = null;
            notificationsEnabled = false;
            writeInProgress = false;
            writeQueue.clear();
        }
    }

    // -------------------------------------------------------------------------
    // Error helpers
    // -------------------------------------------------------------------------

    private void emitError(String code, String message) {
        JSONObject data = payload();

        try {
            data.put("code", code);
            data.put("message", message != null ? message : "");
        } catch (JSONException ignored) { }

        Log.e(TAG, code + ": " + message);
        sendUnityEvent("OnBLEError", data);
    }

    private void emitGattError(String code, int status) {
        JSONObject data = payload();

        try {
            data.put("code", code);
            data.put("status", status);
        } catch (JSONException ignored) { }

        Log.e(TAG, code + ": GATT status " + status);
        sendUnityEvent("OnBLEError", data);
    }
}
