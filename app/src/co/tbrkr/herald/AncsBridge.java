package co.tbrkr.herald;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Bluetooth half of iPhone alerts. The TV advertises as an accessory, an iPhone connects and pairs, and the TV
 * subscribes to that phone's Notification Center Service. Off means off: nothing here touches a Bluetooth API until
 * the owner turns the feature on. All Bluetooth state lives on one thread. Logs hold states and codes only.
 */
final class AncsBridge {
    private static final String TAG = HeraldService.TAG;

    private static final UUID ANCS = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0");
    private static final UUID NOTIFICATION_SOURCE = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD");
    private static final UUID CONTROL_POINT = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9");
    private static final UUID DATA_SOURCE = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB");
    private static final UUID CLIENT_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    /**
     * Herald's own service. Android 11 and earlier cannot advertise a solicitation, so an iPhone app finds the TV by
     * this one instead. Its only characteristic is readable over an encrypted link, which makes iOS offer pairing.
     */
    private static final UUID HERALD_SERVICE = UUID.fromString("575A8955-F024-4A5E-8950-4D60CFFA3320");
    private static final UUID HERALD_PAIR = UUID.fromString("59275ADB-2FED-4AB8-ABB4-91E385FF4D61");

    private static final int MAX_PHONES = 8;
    /** iOS shows the service only once the owner allows notifications for the TV, which can take a while. */
    private static final long[] LOOK_AGAIN_MS = {5_000, 15_000, 30_000, 60_000, 120_000};
    private static final long BOND_EVERY_MS = 60_000;

    private final Context context;
    private final AncsProtocol engine;
    private HandlerThread thread;
    private volatile Handler handler;
    private volatile boolean enabled, advertising, cannotAdvertise;
    private volatile String bluetoothName;
    private final AncsProtocol.Period period = new AncsProtocol.Period();
    private volatile List<String> connected = Collections.emptyList();

    // Everything below belongs to the bridge thread.
    private boolean receiving;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback advertisement;
    private final Map<String, Phone> phones = new LinkedHashMap<>();
    private final Map<String, Integer> failures = new HashMap<>();
    private final Set<String> notPhones = new LinkedHashSet<>();
    private long lastBond = -BOND_EVERY_MS;

    AncsBridge(Context context, AncsProtocol engine) {
        this.context = context;
        this.engine = engine;
    }

    /** The runtime permissions this needs, none before Android 12. */
    static String[] permissions() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[] {Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT} : new String[0];
    }

    static boolean permitted(Context context) {
        for (String permission : permissions())
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Safe to call on any thread and with the settings lock held. The thread starts with the first use. */
    synchronized void configure(boolean on) {
        enabled = on;
        period.set(on);
        if (handler == null) {
            if (!on) return;
            thread = new HandlerThread("herald-ancs");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        handler.post(on ? this::start : this::stop);
    }

    /** Picks up a permission granted since the last attempt. */
    void refresh() { later(this::start, 0); }

    synchronized void close() {
        configure(false);
        if (thread != null) thread.quitSafely();
    }

    /** Reads no Bluetooth API, so it is the same call whether the feature is on or off. */
    Map<String, Object> status() {
        boolean on = enabled, permitted = permitted(context);
        boolean radio = android.provider.Settings.Global.getInt(context.getContentResolver(),
                android.provider.Settings.Global.BLUETOOTH_ON, 0) != 0;
        boolean live = on && permitted && radio;
        if (live && !advertising && !cannotAdvertise) refresh();
        Map<String, Object> out = Json.fields("ok", true,
                "supported", context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && !cannotAdvertise,
                "permission_granted", permitted, "enabled", on, "advertising", live && advertising, "bluetooth_on", radio,
                "connected_devices", live ? connected : Collections.emptyList(),
                "recent_apps", on ? engine.recentApps() : Collections.emptyList());
        String name = live && !cannotAdvertise ? bluetoothName : null;
        if (name != null) out.put("bluetooth_name", name);
        return out;
    }

    private void start() {
        if (!enabled || !permitted(context)) return;
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null) {
                cannotAdvertise = true;
                bluetoothName = null;
                return;
            }
            if (!receiving) {
                IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
                filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
                filter.addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED);
                context.registerReceiver(receiver, filter, null, handler);
                receiving = true;
            }
            if (!adapter.isEnabled()) return;
            bluetoothName = AncsProtocol.cleanName(adapter.getName());
            if (server == null) serve(manager);
            if (advertisement == null) advertise(adapter, true);
            for (BluetoothDevice device : manager.getConnectedDevices(BluetoothProfile.GATT)) connect(device, false);
            for (BluetoothDevice device : adapter.getBondedDevices())
                if (major(device) == BluetoothClass.Device.Major.PHONE) connect(device, true);
        } catch (RuntimeException refused) { // SecurityException included: the owner can revoke access at any time.
            Log.w(TAG, "ancs: could not start Bluetooth: " + refused.getClass().getSimpleName());
        }
    }

    /** Work for later in this on-period. Turning the feature off cancels it, reconnects included. */
    private void later(Runnable work, long delayMs) {
        Handler worker = handler;
        if (worker != null) worker.postDelayed(period.guard(work), delayMs);
    }

    private void stop() {
        if (receiving) {
            context.unregisterReceiver(receiver);
            receiving = false;
        }
        release();
        engine.clear();
        notPhones.clear();
        failures.clear();
        cannotAdvertise = false;
    }

    /** Also the state after Bluetooth itself goes off. */
    private void release() {
        quietly(() -> { if (advertiser != null && advertisement != null) advertiser.stopAdvertising(advertisement); });
        advertiser = null;
        advertisement = null;
        advertising = false;
        bluetoothName = null;
        for (Phone phone : new ArrayList<>(phones.values())) phone.close();
        quietly(() -> { if (server != null) server.close(); });
        server = null;
    }

    private static void quietly(Runnable bluetooth) {
        try { bluetooth.run(); }
        catch (RuntimeException gone) { Log.w(TAG, "ancs: " + gone.getClass().getSimpleName()); }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) start();
                else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) release();
                return;
            }
            if (BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED.equals(intent.getAction())) {
                bluetoothName = AncsProtocol.cleanName(intent.getStringExtra(BluetoothAdapter.EXTRA_LOCAL_NAME));
                return;
            }
            @SuppressWarnings("deprecation") // The typed overload needs Android 13.
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            Phone phone = device == null ? null : phones.get(device.getAddress());
            if (phone == null) return;
            int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            if (bond == BluetoothDevice.BOND_BONDED) phone.discover();
            else if (bond == BluetoothDevice.BOND_NONE) phone.close();
        }
    };

    // ---- The accessory an iPhone sees ----

    private void serve(BluetoothManager manager) {
        server = manager.openGattServer(context, new BluetoothGattServerCallback() {
            @Override public void onConnectionStateChange(BluetoothDevice device, int status, int state) {
                if (state == BluetoothProfile.STATE_CONNECTED) later(() -> arrived(device), 0);
            }

            @Override public void onCharacteristicReadRequest(BluetoothDevice device, int request, int offset,
                    BluetoothGattCharacteristic characteristic) {
                later(() -> quietly(() -> {
                    if (server != null) server.sendResponse(device, request,
                            offset > 0 ? BluetoothGatt.GATT_INVALID_OFFSET : BluetoothGatt.GATT_SUCCESS, offset, new byte[] {1});
                }), 0);
            }
        });
        if (server == null) return;
        BluetoothGattService service = new BluetoothGattService(HERALD_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        service.addCharacteristic(new BluetoothGattCharacteristic(HERALD_PAIR,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED));
        server.addService(service);
    }

    private void advertise(BluetoothAdapter adapter, boolean named) {
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            cannotAdvertise = true;
            bluetoothName = null;
            Log.w(TAG, "ancs: this TV cannot advertise over Bluetooth");
            return;
        }
        AdvertiseSettings how = new AdvertiseSettings.Builder().setConnectable(true).setTimeout(0)
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build();
        AdvertiseData.Builder data = new AdvertiseData.Builder();
        if (Build.VERSION.SDK_INT >= 31) data.addServiceSolicitationUuid(new ParcelUuid(ANCS));
        else data.addServiceUuid(new ParcelUuid(HERALD_SERVICE));
        AdvertiseCallback mine = new AdvertiseCallback() {
            @Override public void onStartSuccess(AdvertiseSettings settings) {
                later(() -> { if (advertisement == this) advertising = true; }, 0);
            }

            @Override public void onStartFailure(int code) {
                later(() -> {
                    if (advertisement != this) return;
                    Log.w(TAG, "ancs: advertising failed, code " + code);
                    advertisement = null;
                    advertising = false;
                    if (code == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                        cannotAdvertise = true;
                        bluetoothName = null;
                    }
                    // A long TV name does not fit. iOS then asks for the name after it connects.
                    else if (code == ADVERTISE_FAILED_DATA_TOO_LARGE && named) quietly(() -> advertise(adapter, false));
                    else later(AncsBridge.this::start, 30_000);
                }, 0);
            }
        };
        advertisement = mine;
        try {
            advertiser.startAdvertising(how, data.build(),
                    new AdvertiseData.Builder().setIncludeDeviceName(named).build(), mine);
        } catch (RuntimeException refused) {
            advertisement = null;
            throw refused;
        }
    }

    // ---- The iPhone's own service ----

    private static int major(BluetoothDevice device) {
        BluetoothClass type = device.getBluetoothClass();
        return type == null ? BluetoothClass.Device.Major.UNCATEGORIZED : type.getMajorDeviceClass();
    }

    private void arrived(BluetoothDevice device) {
        quietly(() -> {
            Phone waiting = phones.get(device.getAddress());
            if (waiting != null && waiting.waits && !waiting.linked) waiting.close(); // It was listening for this phone to come back.
            connect(device, false);
        });
    }

    /** wait: listen for a paired phone that is away instead of connecting now. */
    private void connect(BluetoothDevice device, boolean wait) {
        String address = device.getAddress();
        if (!enabled || phones.containsKey(address) || notPhones.contains(address) || phones.size() >= MAX_PHONES) return;
        int major = major(device);
        // The TV's own remote, soundbar and headphones also show up here.
        if (major == BluetoothClass.Device.Major.PERIPHERAL || major == BluetoothClass.Device.Major.AUDIO_VIDEO) return;
        Phone phone = new Phone(device, wait);
        phones.put(address, phone);
        phone.gatt = device.connectGatt(context, wait, phone, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, handler);
        if (phone.gatt == null) phones.remove(address);
    }

    private void showConnected() {
        List<String> names = new ArrayList<>();
        for (Phone phone : phones.values()) {
            if (!phone.ready) continue;
            String name = null;
            try { name = phone.device.getName(); } catch (RuntimeException refused) { /* Still connected. */ }
            names.add(name == null || name.trim().isEmpty() ? "iPhone" : name);
        }
        connected = Collections.unmodifiableList(names);
    }

    /** One link. Android delivers these callbacks on the bridge thread. */
    private final class Phone extends BluetoothGattCallback {
        final BluetoothDevice device;
        final boolean waits;
        BluetoothGatt gatt;
        /** Connected, and then subscribed to its alerts. */
        boolean linked, ready;
        AncsProtocol.Session session;
        private BluetoothGattCharacteristic source, control;
        private boolean closed;
        private final AncsProtocol.Writes writes = new AncsProtocol.Writes();
        private int looks;

        Phone(BluetoothDevice device, boolean waits) {
            this.device = device;
            this.waits = waits;
        }

        void close() {
            if (closed) return;
            closed = true;
            ready = false;
            session = null;
            phones.remove(device.getAddress(), this);
            BluetoothGatt link = gatt;
            gatt = null;
            quietly(() -> { if (link != null) link.close(); });
            showConnected();
        }

        private boolean stale(BluetoothGatt from) { return closed || gatt != null && from != gatt; }

        @Override public void onConnectionStateChange(BluetoothGatt from, int status, int state) {
            if (stale(from)) return;
            if (state == BluetoothProfile.STATE_CONNECTED) {
                linked = true;
                gatt = from;
                discover();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                boolean subscribed = ready;
                close();
                String address = device.getAddress();
                if (subscribed) {
                    failures.remove(address);
                    later(() -> quietly(() -> { if (enabled) connect(device, true); }), 2_000);
                } else if (failures.merge(address, 1, Integer::sum) <= 3) {
                    // The first connection to a phone often fails while the radio settles.
                    later(() -> quietly(() -> { if (enabled) connect(device, bonded()); }), 2_000);
                }
                if (failures.size() > 64) failures.clear();
            }
        }

        private boolean bonded() { return device.getBondState() == BluetoothDevice.BOND_BONDED; }

        void discover() {
            quietly(() -> {
                if (!closed && linked && session == null && gatt != null && !gatt.discoverServices()) lookAgain();
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt from, int status) {
            if (stale(from) || session != null) return;
            quietly(() -> {
                BluetoothGattService ancs = status == BluetoothGatt.GATT_SUCCESS ? from.getService(ANCS) : null;
                if (!bonded()) {
                    bond();
                    return;
                }
                source = ancs == null ? null : ancs.getCharacteristic(NOTIFICATION_SOURCE);
                control = ancs == null ? null : ancs.getCharacteristic(CONTROL_POINT);
                BluetoothGattCharacteristic data = ancs == null ? null : ancs.getCharacteristic(DATA_SOURCE);
                // Replies first, so none is missed once alerts start.
                if (source == null || control == null || data == null || !subscribe(data)) lookAgain();
            });
        }

        private void bond() {
            if (device.getBondState() == BluetoothDevice.BOND_BONDING) return; // The phone asked first.
            long now = android.os.SystemClock.elapsedRealtime();
            // Anything in range can connect. It cannot fill the TV with pairing requests.
            if (now - lastBond < BOND_EVERY_MS || !device.createBond()) {
                later(() -> { if (!closed && session == null && !bonded()) close(); }, BOND_EVERY_MS);
                return;
            }
            lastBond = now;
        }

        private void lookAgain() {
            if (looks < LOOK_AGAIN_MS.length) {
                later(this::discover, LOOK_AGAIN_MS[looks++]);
                return;
            }
            if (notPhones.size() >= 64) notPhones.remove(notPhones.iterator().next());
            notPhones.add(device.getAddress());
            close();
        }

        @Override public void onServiceChanged(BluetoothGatt from) { // Android 12 and later
            if (stale(from)) return;
            if (writes.saturated()) {
                retireAndReconnect();
                return;
            }
            restart();
            looks = 0;
            showConnected();
            discover();
        }

        private void retireAndReconnect() {
            Log.w(TAG, "ancs: write callbacks stalled; reconnecting");
            close();
            later(() -> quietly(() -> { if (enabled) connect(device, true); }), 2_000);
        }

        private void restart() {
            session = null;
            ready = false;
            writes.reset();
        }

        @SuppressWarnings("deprecation")
        private boolean subscribe(BluetoothGattCharacteristic characteristic) {
            BluetoothGattDescriptor config = characteristic.getDescriptor(CLIENT_CONFIG);
            if (config == null || !gatt.setCharacteristicNotification(characteristic, true)) return false;
            byte[] on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            if (Build.VERSION.SDK_INT >= 33) return gatt.writeDescriptor(config, on) == 0;
            return config.setValue(on) && gatt.writeDescriptor(config);
        }

        @Override public void onDescriptorWrite(BluetoothGatt from, BluetoothGattDescriptor descriptor, int status) {
            if (stale(from) || ready) return;
            boolean replies = DATA_SOURCE.equals(descriptor.getCharacteristic().getUuid());
            if (status == BluetoothGatt.GATT_SUCCESS && !replies) {
                ready = true;
                looks = 0;
                failures.remove(device.getAddress());
                showConnected();
                Log.i(TAG, "ancs: phone connected");
                return;
            }
            boolean[] asked = {false};
            if (status == BluetoothGatt.GATT_SUCCESS) {
                session = engine.open(); // The phone starts sending the moment it accepts the second subscription.
                quietly(() -> asked[0] = subscribe(source));
            }
            if (!asked[0]) {
                restart();
                lookAgain();
            }
        }

        @Override @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt from, BluetoothGattCharacteristic characteristic) { // Before Android 13
            received(from, characteristic, characteristic.getValue());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt from, BluetoothGattCharacteristic characteristic, byte[] value) {
            received(from, characteristic, value);
        }

        private void received(BluetoothGatt from, BluetoothGattCharacteristic characteristic, byte[] value) {
            if (stale(from) || session == null) return;
            if (NOTIFICATION_SOURCE.equals(characteristic.getUuid())) send(session.notice(value));
            else if (DATA_SOURCE.equals(characteristic.getUuid())) send(session.data(value));
        }

        private void send(byte[] request) {
            if (request == null || closed || gatt == null) return;
            int write = writes.begin(request); // 0: waits for in-flight write; -1: callbacks stalled, reconnect fresh.
            if (write == 0) return;
            if (write < 0) {
                retireAndReconnect();
                return;
            }
            boolean[] sent = {false};
            quietly(() -> sent[0] = write(request));
            if (!sent[0]) {
                writes.failed();
                later(() -> { if (session != null) send(session.refused()); }, 500);
                return;
            }
            later(() -> expire(write), AncsProtocol.REPLY_MS + 100);
        }

        private void expire(int write) {
            if (closed) return;
            // Android never reported this write. Free the line so later requests aren't stuck behind it.
            byte[] waiting = writes.lost(write);
            if (waiting != null) {
                send(waiting);
                return;
            }
            if (session == null) return;
            byte[] request = session.expire();
            if (request != null) send(request);
        }

        @SuppressWarnings("deprecation")
        private boolean write(byte[] request) {
            if (Build.VERSION.SDK_INT >= 33)
                return gatt.writeCharacteristic(control, request, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0;
            control.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            return control.setValue(request) && gatt.writeCharacteristic(control);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt from, BluetoothGattCharacteristic characteristic, int status) {
            // A late report of a write given up as lost leaves the line to the write in flight. Its alert already moved on.
            if (stale(from) || !writes.done()) return;
            byte[] waiting = writes.waiting();
            if (waiting != null) send(waiting);
            else if (status != BluetoothGatt.GATT_SUCCESS && session != null) send(session.refused());
        }
    }
}
