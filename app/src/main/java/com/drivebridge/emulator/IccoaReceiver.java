package com.drivebridge.emulator;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Surface;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;

final class IccoaReceiver implements AutoCloseable {
    private static final String SDK = "com.ucar.vehiclesdk.";
    private static final int DISCONNECTED = 1;
    private static final int CONNECTED = 2;
    private static final int FAILED = 3;
    private static final int SINK_READY = 4;
    private static final int SINK_STOPPED = 5;

    interface Ui {
        void waiting();
        void pairing(String pin, String name);
        void playing();
        void failed(String reason);
    }

    private final Context context;
    private final Ui ui;
    private final Surface surface;
    private final int width;
    private final int height;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Object adapter;
    private Object connectListener;
    private Object initCallback;
    private Object surfaceCallback;
    private boolean closed;
    private boolean casting;
    private boolean linked;
    private int attempts;
    private final Runnable castRetry = this::startCast;
    private final Runnable advertiseRetry = this::advertise;

    IccoaReceiver(Context context, Ui ui, Surface surface, int width, int height) {
        this.context = context.getApplicationContext();
        this.ui = ui;
        this.surface = surface;
        this.width = width;
        this.height = height;
    }

    static boolean sdkPresent() {
        try {
            Class.forName(SDK + "UCarAdapter", false, IccoaReceiver.class.getClassLoader());
            return true;
        } catch (LinkageError | ClassNotFoundException missing) {
            return false;
        }
    }

    void start(int fps, int densityDpi) {
        try {
            Class<?> configType = type("UCarConfig");
            Class<?> connectType = type("ICarConnectListener");
            Class<?> callbackType = type("ICarInitCallback");
            Class<?> surfaceType = type("IAppSurfaceStateListener");

            Object config = configuration(fps, densityDpi);
            adapter = type("UCarAdapter").getMethod("getInstance").invoke(null);
            connectListener = listener(connectType, (proxy, method, args) -> {
                if (method.getName().equals("onPinCode") && args != null && args.length >= 2) {
                    String pin = String.valueOf(args[0]);
                    String name = String.valueOf(args[1]);
                    main.post(() -> {
                        if (!closed && pin.matches("[0-9]{4,8}")) ui.pairing(pin, name.substring(0, Math.min(name.length(), 64)));
                    });
                } else if (method.getName().equals("onConnectStateChanged") && args != null && args.length >= 3
                        && args[1] instanceof Integer state && args[2] instanceof Integer parameter) {
                    main.post(() -> connection(state, parameter));
                }
                return null;
            });
            initCallback = listener(callbackType, (proxy, method, args) -> {
                if (method.getName().equals("onInitSuccess")) main.post(this::advertise);
                if (method.getName().equals("onInitFailed") && args != null && args.length > 0) {
                    main.post(() -> fail("ICCOA SDK initialization: " + args[0]));
                }
                return null;
            });
            surfaceCallback = listener(surfaceType, (proxy, method, args) -> {
                if (method.getName().equals("onSurfaceReady")) main.post(() -> { if (!closed) ui.playing(); });
                return null;
            });
            call(adapter, "registerCarConnectListener", new Class<?>[]{connectType}, connectListener);
            Object accepted = call(adapter, "init", new Class<?>[]{Context.class, configType, callbackType},
                    context, config, initCallback);
            if (Boolean.FALSE.equals(accepted)) fail("ICCOA SDK did not accept initialization");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failure) {
            fail("ICCOA SDK unavailable: " + failure.getClass().getSimpleName());
        }
    }

    private Object configuration(int fps, int densityDpi) throws ReflectiveOperationException {
        Object config = type("UCarConfig$Builder").getConstructor().newInstance();
        Object modes = type("UCarCommon$WorkMode$Builder").getConstructor().newInstance();
        set(modes, "setSupportNormalCast", boolean.class, true);
        set(modes, "setSupportAppFullScreenCast", boolean.class, false);
        set(modes, "setSupportAppWindowCast", boolean.class, false);
        set(config, "setSupportedWorkModes", type("UCarCommon$WorkMode"), call(modes, "build", new Class<?>[0]));
        set(config, "setCarBrMac", byte[].class, receiverIdentity());
        set(config, "setDpi", int.class, Math.max(120, Math.min(densityDpi, 640)));
        set(config, "setRealDpi", int.class, Math.max(120, Math.min(densityDpi, 640)));
        set(config, "setFps", int.class, Math.max(15, Math.min(fps, 60)));
        set(config, "setScreenWidth", int.class, width);
        set(config, "setScreenHeight", int.class, height);
        set(config, "setVideoDisplayWidth", int.class, width);
        set(config, "setVideoDisplayHeight", int.class, height);
        set(config, "setSupportP2P", boolean.class, true);
        set(config, "setSupportSoftAP", boolean.class, false);
        set(config, "setSupportHevc", boolean.class, false);
        set(config, "setSupportMic", boolean.class, false);
        try (var resource = context.getAssets().open("ccd.data")) {
            set(config, "setCcdFilePath", String.class, "ccd.data");
        } catch (java.io.IOException absent) {
            // The SDK may provide its registration through its own resources.
        }
        return call(config, "build", new Class<?>[0]);
    }

    private byte[] receiverIdentity() {
        var preferences = context.getSharedPreferences("iccoa_receiver", Context.MODE_PRIVATE);
        String stored = preferences.getString("receiver_id", "");
        byte[] identity = Base64.decode(stored, Base64.NO_WRAP);
        if (identity.length == 6) return identity;
        identity = new byte[6];
        new SecureRandom().nextBytes(identity);
        identity[0] = (byte) ((identity[0] & 0xfc) | 2);
        preferences.edit().putString("receiver_id", Base64.encodeToString(identity, Base64.NO_WRAP)).apply();
        return identity;
    }

    private void advertise() {
        if (closed || linked) return;
        try {
            if (Boolean.FALSE.equals(call(adapter, "startAdvertise", new Class<?>[0]))) {
                fail("ICCOA could not start wireless discovery");
                return;
            }
            ui.waiting();
        } catch (ReflectiveOperationException | RuntimeException error) {
            fail("ICCOA discovery could not start");
        }
    }

    private void connection(int state, int parameter) {
        if (closed) return;
        switch (state) {
            case CONNECTED, SINK_READY -> {
                linked = true;
                startCast();
            }
            case DISCONNECTED, SINK_STOPPED -> {
                casting = false;
                linked = false;
                attempts = 0;
                main.removeCallbacks(castRetry);
                ui.waiting();
                if (state == DISCONNECTED) {
                    safe("stopAdvertise");
                    main.removeCallbacks(advertiseRetry);
                    main.postDelayed(advertiseRetry, 1200);
                }
            }
            case FAILED -> fail("ICCOA connection failed (" + parameter + ")");
            default -> {}
        }
    }

    private void startCast() {
        if (closed || casting || !linked) return;
        main.removeCallbacks(castRetry);
        if (surface.isValid()) {
            try {
                casting = Boolean.TRUE.equals(call(adapter, "startCast",
                        new Class<?>[]{Surface.class, int.class, int.class, type("IAppSurfaceStateListener")},
                        surface, width, height, surfaceCallback));
            } catch (ReflectiveOperationException | RuntimeException failure) {
                fail("ICCOA could not open the projection surface");
                return;
            }
        }
        if (!casting && ++attempts <= 12) main.postDelayed(castRetry, 500);
        else if (!casting) fail("ICCOA projection surface timed out");
    }

    void touch(int action, int[] ids, int[] xs, int[] ys) {
        if (!casting || closed || ids.length == 0) return;
        try {
            call(adapter, "sendTouchEvent", new Class<?>[]{int.class, int.class, int[].class, int[].class, int[].class},
                    action, ids.length, ids, xs, ys);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            fail("ICCOA could not send touch input");
        }
    }

    private void fail(String message) {
        if (!closed) ui.failed(message);
    }

    private void safe(String method) {
        if (adapter == null) return;
        try { call(adapter, method, new Class<?>[0]); }
        catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(castRetry);
        main.removeCallbacks(advertiseRetry);
        safe("pauseCast");
        safe("stopAdvertise");
        safe("disconnect");
        try {
            if (adapter != null && connectListener != null) {
                call(adapter, "unregisterCarConnectListener", new Class<?>[]{type("ICarConnectListener")}, connectListener);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        safe("deInit");
        adapter = null;
        connectListener = initCallback = surfaceCallback = null;
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(SDK + name);
    }

    private static void set(Object instance, String name, Class<?> type, Object value)
            throws ReflectiveOperationException {
        call(instance, name, new Class<?>[]{type}, value);
    }

    private static Object call(Object instance, String name, Class<?>[] types, Object... arguments)
            throws ReflectiveOperationException {
        try {
            return instance.getClass().getMethod(name, types).invoke(instance, arguments);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException error) throw error;
            throw failure;
        }
    }

    private static Object listener(Class<?> type, InvocationHandler target) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, values) ->
                switch (method.getName()) {
                    case "equals" -> proxy == values[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> type.getSimpleName();
                    default -> target.invoke(proxy, method, values);
                });
    }
}
