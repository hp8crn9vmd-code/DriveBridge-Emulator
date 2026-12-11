package com.drivebridge.emulator;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public final class UsbPort {
    private static final int GOOGLE_VENDOR = 0x18d1;
    private static final int BUFFER_SIZE = 16 * 1024;
    private final UsbManager manager;
    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final UsbInterface intf;
    private final UsbEndpoint input;
    private final UsbEndpoint output;
    private final byte[] recvBuffer = new byte[BUFFER_SIZE];
    private final AtomicBoolean closed = new AtomicBoolean();

    private UsbPort(UsbManager manager, UsbDevice device, UsbDeviceConnection connection,
                    UsbInterface intf, UsbEndpoint input, UsbEndpoint output) {
        this.manager = manager;
        this.device = device;
        this.connection = connection;
        this.intf = intf;
        this.input = input;
        this.output = output;
    }

    static boolean isAccessory(UsbDevice device) {
        int pid = device.getProductId();
        return device.getVendorId() == GOOGLE_VENDOR && (pid == 0x2d00 || pid == 0x2d01);
    }

    static String physicalPort(UsbDevice device) {
        String path = device.getDeviceName();
        return path.substring(0, path.lastIndexOf('/') + 1);
    }

    static void startAccessory(UsbManager manager, UsbDevice device, String protocol) throws IOException {
        UsbDeviceConnection conn = manager.openDevice(device);
        if (conn == null) throw new IOException("USB permission or opening failed");
        try {
            byte[] version = new byte[2];
            int size = conn.controlTransfer(0xc0, 51, 0, 0, version, 2, 1000);
            if (size != 2 || ((version[1] & 255) << 8 | version[0] & 255) == 0) {
                throw new IOException("The selected device does not expose Android Open Accessory");
            }
            String[] identity = switch (protocol) {
                case "carbit" -> new String[]{"Carbit", "CarbitDriverOversea", "CarbitLink", "1.0", "", "HSD"};
                case "welink" -> new String[]{"Mapbar,Inc", "WeLink", "WeLink", "1.0", "", "HSD"};
                default -> new String[]{"Baidu", "CarLife", "Baidu CarLife", "1.0.0",
                        "http://carlife.baidu.com/", "0720SerialNo."};
            };
            for (int i = 0; i < identity.length; i++) {
                byte[] data = (identity[i] + "\0").getBytes(StandardCharsets.UTF_8);
                if (conn.controlTransfer(0x40, 52, 0, i, data, data.length, 1000) != data.length) {
                    throw new IOException("USB accessory identity transfer failed");
                }
            }
            if (conn.controlTransfer(0x40, 53, 0, 0, null, 0, 1000) < 0) {
                throw new IOException("The selected device refused accessory mode");
            }
        } finally {
            conn.close();
        }
    }

    static UsbPort open(UsbManager manager, UsbDevice device) throws IOException {
        if (!isAccessory(device)) throw new IOException("The selected USB device is not in accessory mode");
        UsbDeviceConnection conn = manager.openDevice(device);
        if (conn == null) throw new IOException("USB permission or opening failed");
        boolean success = false;
        try {
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface it = device.getInterface(i);
                // Interface 1 on a composite 2d01 device belongs to ADB.
                if (it.getId() != 0) continue;
                UsbEndpoint in = null;
                UsbEndpoint out = null;
                for (int j = 0; j < it.getEndpointCount(); j++) {
                    UsbEndpoint ep = it.getEndpoint(j);
                    if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep;
                    else out = ep;
                }
                if (in != null && out != null && conn.claimInterface(it, false)) {
                    success = true;
                    return new UsbPort(manager, device, conn, it, in, out);
                }
            }
            throw new IOException("CarLife USB interface is unavailable");
        } finally {
            if (!success) conn.close();
        }
    }

    public byte[] read(int size, int timeoutMs) {
        if (closed.get()) return null;
        int count = connection.bulkTransfer(input, recvBuffer, Math.min(size, recvBuffer.length), timeoutMs);
        if (count > 0) return Arrays.copyOf(recvBuffer, count);
        if (closed.get() || !manager.getDeviceList().containsKey(device.getDeviceName())) return null;
        return new byte[0];
    }

    public void write(byte[] packet, int timeoutMs) throws IOException {
        if (closed.get() || packet.length < 16) throw new IOException("CarLife USB is closed");
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        writePart(packet, 0, 8, deadline);
        writePart(packet, 8, packet.length, deadline);
    }

    public void writeRecord(byte[] header, byte[] body, int timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        writePart(header, 0, header.length, deadline);
        writePart(body, 0, body.length, deadline);
    }

    synchronized void sendKeyboard(byte[] descriptor, byte[] reports, java.util.function.BooleanSupplier active) throws IOException {
        if (descriptor.length == 0 || descriptor.length > 128 || reports.length % 8 != 0 || reports.length > 32768) {
            throw new IOException("Invalid USB HID keyboard report");
        }
        final int id = 1;
        byte[] release = new byte[8];
        hid(54, id, descriptor.length, null);
        try {
            for (int at = 0; at < descriptor.length; at += 64) {
                hid(56, id, at, Arrays.copyOfRange(descriptor, at, Math.min(at + 64, descriptor.length)));
            }
            long prepareUntil = SystemClock.elapsedRealtime() + 800;
            while (active.getAsBoolean()) {
                try {
                    hid(57, id, 0, release);
                    break;
                } catch (IOException failure) {
                    if (SystemClock.elapsedRealtime() >= prepareUntil) throw failure;
                    SystemClock.sleep(25);
                }
            }
            for (int at = 0; at < reports.length && active.getAsBoolean(); at += 8) {
                hid(57, id, 0, Arrays.copyOfRange(reports, at, at + 8));
                hid(57, id, 0, release);
                SystemClock.sleep(10);
            }
        } finally {
            if (!closed.get()) {
                try { hid(57, id, 0, release); } catch (IOException ignored) {}
                try { hid(55, id, 0, null); } catch (IOException ignored) {}
            }
        }
    }

    private void hid(int request, int id, int index, byte[] data) throws IOException {
        int size = data == null ? 0 : data.length;
        if (closed.get() || connection.controlTransfer(0x40, request, id, index, data, size, 350) != size) {
            throw new IOException("The USB device did not accept the AOA 2.0 keyboard request");
        }
    }

    private void writePart(byte[] packet, int offset, int end, long deadline) throws IOException {
        while (offset < end) {
            int remaining = (int) (deadline - SystemClock.elapsedRealtime());
            if (remaining <= 0 || closed.get()) throw new IOException("CarLife USB write timed out");
            int count = connection.bulkTransfer(output, packet, offset, Math.min(end - offset, BUFFER_SIZE), remaining);
            if (count <= 0) throw new IOException("CarLife USB transfer failed");
            offset += count;
        }
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            connection.releaseInterface(intf);
            connection.close();
        }
    }
}
