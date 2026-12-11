package com.drivebridge.emulator;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.MediaPlayer;
import android.net.wifi.WifiManager;
import androidx.core.content.ContextCompat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int BACKGROUND = 0xff0b1420;
    private static final int PANEL = 0xff172637;
    private static final int SECONDARY = 0xffa8bbcb;
    private static final int ACCENT = 0xff68e2d4;
    private static final String USB_PERMISSION = "com.drivebridge.emulator.USB_PERMISSION";
    private static final String[] RESOLUTIONS = {"1280 × 720", "1920 × 1080", "1920 × 720", "1080 × 1080", "800 × 480"};
    private static final int[][] SIZES = {{1280,720}, {1920,1080}, {1920,720}, {1080,1080}, {800,480}};
    private static final int[] RATES = {30, 24, 25, 60};
    private static final String[] TOUCH_PROFILES = {"LEGACY_DUAL", "LEGACY_SINGLE", "ACTION3_MULTI"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService sessions = Executors.newSingleThreadExecutor();
    private final ExecutorService discovery = Executors.newSingleThreadExecutor();
    private final ExecutorService stopping = Executors.newSingleThreadExecutor();
    private final List<String> history = new ArrayList<>();
    private final Set<String> seenUsb = new HashSet<>();
    private volatile boolean alive = true;
    private volatile int generation;
    private volatile PyObject receiver;
    private SharedPreferences preferences;
    private UsbManager usbManager;
    private UsbDevice permissionDevice;
    private int permissionGeneration;
    private boolean permissionPending;
    private TextureView projection;
    private Surface surface;
    private volatile Playback playback;
    private MediaPlayer demo;
    private FrameLayout screen;
    private TextView status;
    private TextView detail;
    private TextView route;
    private TextView track;
    private ImageView routeIcon;
    private ImageView cover;
    private Button disconnect;
    private boolean connected;
    private String liveProtocol = "carlife";
    private String localAddress;
    private Button resetButton, homeButton, backButton;
    private boolean acceptedGesture;
    private int touchMode;
    private final int[] legacyContact = {-1, -1};
    private boolean busy;
    private int width = 1280;
    private int height = 720;
    private int frameRate = 30;

    private final BroadcastReceiver usbPermission = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!USB_PERMISSION.equals(intent.getAction()) || !permissionPending) return;
            UsbDevice granted;
            if (Build.VERSION.SDK_INT >= 33) granted = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
            else granted = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (permissionDevice == null || !permissionDevice.equals(granted)) return;
            permissionPending = false;
            permissionDevice = null;
            if (permissionGeneration != generation || !alive) return;
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usbManager.hasPermission(granted)) {
                openUsb(granted, permissionGeneration);
            } else {
                finishSession(permissionGeneration, getString(R.string.usb_denied));
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("emulator", MODE_PRIVATE);
        usbManager = getSystemService(UsbManager.class);
        ContextCompat.registerReceiver(this, usbPermission, new IntentFilter(USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        buildUi();
    }

    private void buildUi() {
        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);
        int padding = dp(14);
        root.setPadding(padding, padding, padding, padding);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            WindowInsets current = insets;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = current.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(padding + bars.left, padding + bars.top, padding + bars.right, padding + bars.bottom);
            } else {
                view.setPadding(padding + current.getSystemWindowInsetLeft(), padding + current.getSystemWindowInsetTop(),
                        padding + current.getSystemWindowInsetRight(), padding + current.getSystemWindowInsetBottom());
            }
            return insets;
        });
        TextView title = text(getString(R.string.app_name), 25, Color.WHITE);
        title.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        root.addView(title);

        LinearLayout connections = row();
        connections.addView(button(R.string.connect_wifi, () -> selectProtocol(false)));
        connections.addView(button(R.string.connect_usb, () -> selectProtocol(true)));
        connections.addView(button(R.string.demo, this::startDemo));
        connections.addView(button(R.string.settings, this::settings));
        root.addView(scroller(connections));

        screen = new FrameLayout(this);
        screen.setBackgroundColor(Color.BLACK);
        projection = new TextureView(this);
        projection.setSurfaceTextureListener(this);
        projection.setOnTouchListener((view, motion) -> touch(motion));
        projection.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        screen.addView(projection, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        screen.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> fitProjection());
        root.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1f));

        status = text(getString(R.string.waiting), 15, ACCENT);
        status.setPadding(0, dp(8), 0, dp(2));
        root.addView(status);
        detail = text("", 12, SECONDARY);
        root.addView(detail);

        LinearLayout cluster = row();
        cluster.setGravity(Gravity.CENTER_VERTICAL);
        routeIcon = icon(cluster);
        route = text("", 14, Color.WHITE);
        cluster.addView(route, new LinearLayout.LayoutParams(0, -2, 1));
        cover = icon(cluster);
        track = text("", 14, SECONDARY);
        cluster.addView(track, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(cluster);

        LinearLayout actions = row();
        homeButton = button(R.string.home, () -> control("key", 1));
        backButton = button(R.string.back, () -> control("key", 14));
        resetButton = button(R.string.reset, () -> control("reset"));
        actions.addView(homeButton);
        actions.addView(backButton);
        actions.addView(resetButton);
        refreshControls();
        disconnect = button(R.string.disconnect, () -> disconnect(true));
        disconnect.setEnabled(false);
        actions.addView(disconnect);
        actions.addView(button(R.string.diagnostics, this::showDiagnostics));
        root.addView(scroller(actions));
        setContentView(root);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private HorizontalScrollView scroller(LinearLayout child) {
        HorizontalScrollView result = new HorizontalScrollView(this);
        result.setHorizontalScrollBarEnabled(false);
        result.addView(child);
        return result;
    }

    private TextView text(String value, int size, int color) {
        TextView result = new TextView(this);
        result.setText(value);
        result.setTextSize(size);
        result.setTextColor(color);
        return result;
    }

    private Button button(int label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(PANEL));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private ImageView icon(LinearLayout parent) {
        ImageView view = new ImageView(this);
        view.setVisibility(View.GONE);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        parent.addView(view, new LinearLayout.LayoutParams(dp(36), dp(36)));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void fitProjection() {
        int availableWidth = screen.getWidth();
        int availableHeight = screen.getHeight();
        if (availableWidth <= 0 || availableHeight <= 0) return;
        float scale = Math.min(availableWidth / (float) width, availableHeight / (float) height);
        int w = Math.round(width * scale), h = Math.round(height * scale);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) projection.getLayoutParams();
        if (params.width != w || params.height != h) {
            params.width = w;
            params.height = h;
            projection.setLayoutParams(params);
        }
    }

    private void selectProtocol(boolean usb) {
        String[] ids = usb ? new String[]{"carlife", "carbit", "welink"} : new String[]{"carlife", "carbit"};
        String[] labels = new String[ids.length];
        for (int i = 0; i < ids.length; i++) labels[i] = protocolName(ids[i]);
        new AlertDialog.Builder(this).setTitle(usb ? R.string.connect_usb : R.string.connect_wifi)
                .setItems(labels, (dialog, i) -> {
                    String protocol = ids[i];
                    if (usb) selectUsb(protocol);
                    else if (protocol.equals("carlife")) showWifi();
                    else selectCarbitAddress();
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private static String protocolName(String protocol) {
        return switch (protocol) {
            case "carbit" -> "CarbitLink";
            case "welink" -> "WeLink A1";
            default -> "CarLife";
        };
    }

    private void selectCarbitAddress() {
        List<String> addresses = new ArrayList<>();
        try {
            var interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                for (InterfaceAddress entry : network.getInterfaceAddresses()) {
                    if (entry.getAddress() instanceof Inet4Address) {
                        addresses.add(entry.getAddress().getHostAddress() + "/" + entry.getNetworkPrefixLength());
                    }
                }
            }
        } catch (SocketException error) {
            addHistory(errorText(error));
        }
        if (addresses.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("CarbitLink").setMessage(R.string.no_interface)
                    .setPositiveButton(R.string.done, null).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle(R.string.local_address).setItems(addresses.toArray(new String[0]),
                (dialog, index) -> beginWifi(addresses.get(index), "carbit"))
                .setNegativeButton(R.string.cancel, null).show();
    }

    private void showWifi() {
        LinearLayout form = column();
        form.setPadding(dp(22), dp(4), dp(22), 0);
        form.addView(text(getString(R.string.wifi_help), 14, SECONDARY));
        EditText host = new EditText(this);
        host.setSingleLine();
        host.setHint(R.string.ip_address);
        host.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        host.setText(preferences.getString("host", ""));
        form.addView(host);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.connect_wifi)
                .setView(form).setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.discover, null).setPositiveButton(R.string.connect, null).create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String address = host.getText().toString().trim();
                if (address.isEmpty() || address.length() > 253 || !address.matches("[A-Za-z0-9.:%_-]+")) {
                    host.setError(getString(R.string.ip_address));
                    return;
                }
                preferences.edit().putString("host", address).apply();
                dialog.dismiss();
                beginWifi(address, "carlife");
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> findPhones(dialog, host));
        });
        dialog.show();
    }

    private void findPhones(AlertDialog dialog, EditText host) {
        Button find = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        find.setEnabled(false);
        find.setText(R.string.searching);
        discovery.execute(() -> {
            String[] addresses = new String[0];
            WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
            WifiManager.MulticastLock lock = wifi == null ? null : wifi.createMulticastLock("DriveBridge discovery");
            try {
                if (lock != null) lock.acquire();
                addresses = python("android_receiver").callAttr("nearby_phones").toJava(String[].class);
            } catch (RuntimeException ignored) {
                // Manual IP remains available if broadcasts or the discovery port are unavailable.
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
            }
            String[] result = addresses;
            main.post(() -> {
                if (!alive || !dialog.isShowing()) return;
                find.setEnabled(true);
                find.setText(R.string.discover);
                if (result.length == 0) host.setError(getString(R.string.no_phones));
                else if (result.length == 1) host.setText(result[0]);
                else new AlertDialog.Builder(this).setTitle(R.string.ip_address)
                        .setItems(result, (choices, i) -> host.setText(result[i])).show();
            });
        });
    }

    private void selectUsb(String protocol) {
        if (permissionPending) return;
        List<UsbDevice> devices = new ArrayList<>(usbManager.getDeviceList().values());
        devices.sort(Comparator.comparing((UsbDevice device) -> !UsbPort.isAccessory(device))
                .thenComparing(UsbDevice::getDeviceName));
        if (devices.isEmpty()) {
            new AlertDialog.Builder(this).setTitle(R.string.connect_usb)
                    .setMessage(R.string.no_usb).setPositiveButton(R.string.done, null).show();
            return;
        }
        String[] labels = devices.stream().map(device -> {
            String name = device.getProductName() == null ? getString(R.string.usb_device) : device.getProductName();
            return String.format(java.util.Locale.ROOT, "%s  ·  %04x:%04x", name, device.getVendorId(), device.getProductId());
        }).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle(R.string.usb_title)
                .setItems(labels, (dialog, index) -> {
                    int token = begin("USB AOA", protocol);
                    if (token >= 0) requestUsb(devices.get(index), token);
                }).setNegativeButton(R.string.cancel, null).show();
    }

    private void requestUsb(UsbDevice device, int token) {
        if (usbManager.hasPermission(device)) {
            openUsb(device, token);
            return;
        }
        permissionPending = true;
        permissionDevice = device;
        permissionGeneration = token;
        Intent result = new Intent(USB_PERMISSION).setPackage(getPackageName());
        PendingIntent callback = PendingIntent.getBroadcast(this, token, result, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ONE_SHOT);
        try {
            usbManager.requestPermission(device, callback);
        } catch (RuntimeException failure) {
            permissionPending = false;
            permissionDevice = null;
            finishSession(token, errorText(failure));
        }
    }

    private void openUsb(UsbDevice device, int token) {
        if (token != generation) return;
        if (UsbPort.isAccessory(device)) {
            Launch settings = launchSettings();
            sessions.execute(() -> {
                if (!active(token)) return;
                try {
                    UsbPort port = UsbPort.open(usbManager, device);
                    try {
                        runReceiver(token, settings, "run_usb", port);
                    } finally {
                        port.close();
                    }
                } catch (IOException | RuntimeException error) {
                    main.post(() -> finishSession(token, errorText(error)));
                }
            });
        } else {
            seenUsb.clear();
            seenUsb.addAll(usbManager.getDeviceList().keySet());
            String bus = UsbPort.physicalPort(device);
            String settingsProtocol = liveProtocol;
            setStatus(getString(R.string.usb_wait));
            sessions.execute(() -> {
                if (!active(token)) return;
                try {
                    UsbPort.startAccessory(usbManager, device, settingsProtocol);
                    main.post(() -> findAccessory(token, bus, device.getDeviceName(), android.os.SystemClock.elapsedRealtime() + 9000));
                } catch (IOException | RuntimeException error) {
                    main.post(() -> finishSession(token, errorText(error)));
                }
            });
        }
    }

    private void findAccessory(int token, String bus, String original, long deadline) {
        if (!active(token)) return;
        var devices = usbManager.getDeviceList();
        List<UsbDevice> matches = new ArrayList<>();
        for (UsbDevice device : devices.values()) {
            if (UsbPort.isAccessory(device) && UsbPort.physicalPort(device).equals(bus)
                    && !seenUsb.contains(device.getDeviceName())) matches.add(device);
        }
        if (matches.size() == 1 && !devices.containsKey(original)) {
            requestUsb(matches.get(0), token);
        } else if (android.os.SystemClock.elapsedRealtime() < deadline) {
            main.postDelayed(() -> findAccessory(token, bus, original, deadline), 250);
        } else {
            finishSession(token, getString(R.string.usb_timeout));
        }
    }

    private void beginWifi(String host, String protocol) {
        int token = begin("Wi-Fi", protocol);
        if (token < 0) return;
        localAddress = host.split("/", 2)[0];
        Launch settings = launchSettings();
        sessions.execute(() -> {
            WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
            WifiManager.MulticastLock lock = protocol.equals("carbit") && wifi != null
                    ? wifi.createMulticastLock("DriveBridge CarbitLink") : null;
            try {
                if (lock != null) lock.acquire();
                runReceiver(token, settings, "run_wifi", host);
            } catch (RuntimeException error) {
                main.post(() -> finishSession(token, errorText(error)));
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
            }
        });
    }

    private record Launch(int width, int height, int fps, boolean honda, String touch, String protocol) {}

    private Launch launchSettings() {
        int[] size = SIZES[preferences.getInt("resolution", 0)];
        return new Launch(size[0], size[1], RATES[preferences.getInt("fps", 0)],
                preferences.getInt("profile", 0) == 0, TOUCH_PROFILES[touchMode], liveProtocol);
    }

    private int begin(String transport, String protocol) {
        if (!alive || surface == null || !surface.isValid()) return -1;
        disconnect(false);
        int token = generation;
        busy = true;
        liveProtocol = protocol;
        touchMode = preferences.getInt("touch", 0);
        if (!protocol.equals("carlife") && touchMode == 2) touchMode = 0;
        disconnect.setEnabled(true);
        detail.setText("");
        playback = new Playback(surface);
        playback.setMuted(preferences.getBoolean("muted", false));
        history.clear();
        addHistory(protocolName(protocol) + " · " + transport);
        setStatus(getString(R.string.connecting));
        return token;
    }

    private void runReceiver(int token, Launch settings, String method, Object argument) {
        if (!active(token)) return;
        Playback player = playback;
        if (player == null) return;
        SessionSink sink = new SessionSink(token, player);
        PyObject engine = settings.protocol().equals("carlife")
                ? python("android_receiver").callAttr("Receiver", sink, settings.width(), settings.height(),
                        settings.fps(), settings.honda(), settings.touch())
                : python("android_alternate").callAttr("Alternate", sink, settings.width(), settings.height(),
                        settings.fps(), settings.protocol(), settings.touch());
        if (!active(token)) return;
        receiver = engine;
        try {
            if (active(token)) engine.callAttr(method, argument);
        } finally {
            if (receiver == engine) receiver = null;
        }
    }

    private PyObject python(String module) {
        synchronized (Python.class) {
            if (!Python.isStarted()) Python.start(new AndroidPlatform(getApplicationContext()));
        }
        return Python.getInstance().getModule(module);
    }

    private boolean active(int token) {
        return alive && token == generation;
    }

    private void control(String method, Object... args) {
        PyObject engine = receiver;
        if (!connected || engine == null) return;
        try {
            engine.callAttr(method, args);
        } catch (RuntimeException error) {
            addHistory(errorText(error));
        }
    }

    private boolean touch(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            acceptedGesture = connected;
            legacyContact[0] = event.getPointerId(0);
            legacyContact[1] = -1;
        }
        if (!connected || !acceptedGesture) return false;
        int profile = touchMode;
        int action = event.getActionMasked();
        int maximum = profile == 1 ? 1 : profile == 2 ? 4 : 2;
        int count = event.getPointerCount();
        if (count > maximum) {
            // Finish the old gesture before accepting a different contact count.
            control("cancel_touch");
            acceptedGesture = false;
            return true;
        }
        int index = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP
                ? event.getActionIndex() : 0;
        if (profile == 0 && action == MotionEvent.ACTION_POINTER_DOWN) {
            legacyContact[legacyContact[0] == -1 ? 0 : 1] = event.getPointerId(index);
        }
        int[] ids = new int[count];
        int[] xs = new int[count];
        int[] ys = new int[count];
        for (int i = 0; i < count; i++) {
            int rawId = event.getPointerId(i);
            ids[i] = profile == 0 ? (rawId == legacyContact[0] ? 0 : 1) : rawId;
            xs[i] = scaleCoordinate(event.getX(i), projection.getWidth(), width);
            ys[i] = scaleCoordinate(event.getY(i), projection.getHeight(), height);
        }
        control("touch", action, index, ids, xs, ys);
        if (profile == 0 && action == MotionEvent.ACTION_POINTER_UP) legacyContact[ids[index]] = -1;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) acceptedGesture = false;
        return true;
    }

    private static int scaleCoordinate(float value, int view, int stream) {
        return Math.max(0, Math.min(stream - 1, Math.round(value * stream / Math.max(1, view))));
    }

    private void settings() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout options = column();
        options.setPadding(dp(22), 0, dp(22), dp(10));
        scroll.addView(options);
        Spinner resolution = select(options, R.string.format, RESOLUTIONS, "resolution");
        Spinner fps = select(options, R.string.fps, new String[]{"30", "24", "25", "60"}, "fps");
        Spinner profile = select(options, R.string.profile, new String[]{"CarLife v2 · Honda", "CarLife v1"}, "profile");
        Spinner touch = select(options, R.string.touch_profile, new String[]{"Legacy dual", "Legacy single", "Action3"}, "touch");
        Switch muted = new Switch(this);
        muted.setText(R.string.mute);
        muted.setChecked(preferences.getBoolean("muted", false));
        options.addView(muted);
        options.addView(text(getString(R.string.mode_reconnect), 13, SECONDARY));
        new AlertDialog.Builder(this).setTitle(R.string.settings).setView(scroll)
                .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.done, (dialog, action) -> {
                    preferences.edit().putInt("resolution", resolution.getSelectedItemPosition())
                            .putInt("fps", fps.getSelectedItemPosition()).putInt("profile", profile.getSelectedItemPosition())
                            .putInt("touch", touch.getSelectedItemPosition()).putBoolean("muted", muted.isChecked()).apply();
                    if (playback != null) playback.setMuted(muted.isChecked());
                }).show();
    }

    private Spinner select(LinearLayout parent, int title, String[] choices, String key) {
        TextView label = text(getString(title), 13, SECONDARY);
        label.setPadding(0, dp(8), 0, 0);
        parent.addView(label);
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, choices);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(preferences.getInt(key, 0));
        parent.addView(spinner, new LinearLayout.LayoutParams(-1, dp(44)));
        return spinner;
    }

    private void startDemo() {
        int token = begin("Local H.264 demo", "carlife");
        if (token < 0) return;
        width = 640;
        height = 360;
        fitProjection();
        demo = new MediaPlayer();
        try (AssetFileDescriptor asset = getAssets().openFd("demo.mp4")) {
            demo.setDataSource(asset);
            demo.setSurface(surface);
            demo.setLooping(true);
            demo.setOnPreparedListener(player -> {
                if (!active(token)) return;
                setStatus(getString(R.string.demo_running));
                detail.setText(R.string.demo_playing);
                player.start();
            });
            demo.setOnErrorListener((player, what, extra) -> {
                finishSession(token, "H.264 demo: " + what + " / " + extra);
                return true;
            });
            demo.prepareAsync();
        } catch (IOException | RuntimeException error) {
            finishSession(token, errorText(error));
        }
    }

    private void disconnect(boolean report) {
        generation++;
        permissionPending = false;
        permissionDevice = null;
        connected = false;
        localAddress = null;
        if (resetButton != null) refreshControls();
        acceptedGesture = false;
        busy = false;
        if (disconnect != null) disconnect.setEnabled(false);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (demo != null) {
            demo.release();
            demo = null;
        }
        PyObject oldReceiver = receiver;
        receiver = null;
        Playback oldPlayback = playback;
        playback = null;
        if (oldReceiver != null || oldPlayback != null) {
            stopping.execute(() -> {
                try {
                    if (oldReceiver != null) oldReceiver.callAttr("stop");
                } finally {
                    if (oldPlayback != null) oldPlayback.close();
                }
            });
        }
        if (route != null) showCluster("", 0, "", "", null, null);
        if (report) {
            setStatus(getString(R.string.disconnected));
            detail.setText("");
        }
    }

    private void finishSession(int token, String message) {
        if (!active(token)) return;
        disconnect(true);
        if (!message.isEmpty()) {
            detail.setText(message);
            addHistory(message);
        }
    }

    private void refreshControls() {
        homeButton.setEnabled(connected && !liveProtocol.equals("carbit"));
        backButton.setEnabled(homeButton.isEnabled());
        resetButton.setEnabled(connected && liveProtocol.equals("carlife"));
    }

    private void setStatus(String value) {
        status.setText(value);
        addHistory(value);
    }

    private void addHistory(String entry) {
        if (history.size() >= 40) history.remove(0);
        history.add(entry);
    }

    private void showDiagnostics() {
        String report = getString(R.string.app_name) + " 0.1.0\n" + String.join("\n", history)
                + (detail.length() == 0 ? "" : "\n" + detail.getText());
        ScrollView scroll = new ScrollView(this);
        TextView reportText = text(report, 14, Color.WHITE);
        reportText.setTextIsSelectable(true);
        reportText.setPadding(dp(18), dp(8), dp(18), dp(8));
        scroll.addView(reportText);
        new AlertDialog.Builder(this).setTitle(R.string.diagnostics).setView(scroll)
                .setNegativeButton(R.string.done, null).setPositiveButton(R.string.copy, (dialog, button) -> {
                    getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("DriveBridge", report));
                    Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
                }).show();
    }

    private void showCluster(String road, int distance, String title, String artist, Bitmap icon, Bitmap artwork) {
        route.setText(road + (distance > 0 ? (road.isEmpty() ? "" : " · ") + getString(R.string.distance, distance) : ""));
        track.setText(title + (artist.isEmpty() ? "" : " · " + artist));
        routeIcon.setImageBitmap(icon);
        routeIcon.setVisibility(icon == null ? View.GONE : View.VISIBLE);
        cover.setImageBitmap(artwork);
        cover.setVisibility(artwork == null ? View.GONE : View.VISIBLE);
    }

    static Bitmap preview(byte[] data) {
        if (data.length == 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        int max = Math.max(options.outWidth, options.outHeight);
        if (max <= 0 || max > 8192) return null;
        options.inSampleSize = 1;
        while (max / options.inSampleSize > 160) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    private static String errorText(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surface = new Surface(texture);
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        disconnect(busy);
        if (surface != null) surface.release();
        surface = null;
        return true;
    }

    @Override protected void onStop() {
        super.onStop();
        if (busy && !permissionPending) disconnect(true);
    }

    @Override protected void onDestroy() {
        disconnect(false);
        alive = false;
        sessions.shutdown();
        discovery.shutdown();
        stopping.shutdown();
        unregisterReceiver(usbPermission);
        super.onDestroy();
    }

    public final class SessionSink {
        private final int token;
        private final Playback player;
        private long decoded;

        SessionSink(int token, Playback player) {
            this.token = token;
            this.player = player;
        }

        private void post(Runnable ui) {
            main.post(() -> { if (active(token)) ui.run(); });
        }

        public void stage(String stage) {
            post(() -> {
                if (stage.equals("streaming")) {
                    connected = true;
                    refreshControls();
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    setStatus(getString(R.string.streaming, protocolName(liveProtocol), width, height, frameRate));
                } else if (stage.equals("wait_phone")) {
                    setStatus(getString(R.string.wait_alternate, localAddress));
                } else {
                    setStatus(getString(R.string.negotiating));
                }
            });
        }

        public void videoMode(int w, int h, int fps) {
            player.videoMode(w, h);
            post(() -> {
                width = w;
                height = h;
                frameRate = fps;
                fitProjection();
            });
        }

        public void video(byte[] payload, long timestamp) throws IOException {
            if (active(token)) decoded += player.video(payload, timestamp);
        }

        public void stats(long video, long bytes, long audio) {
            if (!active(token)) return;
            decoded += player.drain();
            long frames = decoded;
            post(() -> detail.setText(getString(R.string.video_packets, video, audio) + "  ·  " + frames + " AVC"));
        }

        public void audioMode(int channel, int rate, int channels, int bits) {
            if (active(token)) player.audioMode(channel, rate, channels, bits);
        }

        public void audio(int channel, byte[] payload) {
            if (active(token)) player.audio(channel, payload);
        }

        public void audioControl(int channel, String action) {
            if (active(token)) player.audioControl(channel, action);
        }

        public void cluster(String road, int distance, String title, String artist, byte[] arrow, byte[] art) {
            if (!active(token)) return;
            Bitmap icon = preview(arrow), artwork = preview(art);
            post(() -> showCluster(road, distance, title, artist, icon, artwork));
        }

        public boolean verifyCarbit(byte[] key, byte[] signature, byte[] expected) {
            if (key.length > 4096 || signature.length > 1024) return false;
            try {
                Cipher verifier = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                verifier.init(Cipher.DECRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(key)));
                return MessageDigest.isEqual(expected, verifier.doFinal(signature));
            } catch (GeneralSecurityException error) {
                return false;
            }
        }

        public void finished(String message) {
            player.close();
            post(() -> finishSession(token, message));
        }
    }
}
