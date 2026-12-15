package com.picomirror.adb;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android USB Host (OTG / USB-C) ADB transport implementing {@link AdbTransport}.
 *
 * Locates the standard Android ADB USB interface (class 0xFF, subclass 0x42, protocol 0x01)
 * with bulk IN/OUT endpoints and bridges USB bulk transfers cleanly to standard Java streams
 * while respecting ADB's separate 24-byte header + payload USB bulk framing.
 */
public final class UsbAdbTransport implements AdbTransport {

    public static final int ADB_INTERFACE_CLASS = 0xFF;
    public static final int ADB_INTERFACE_SUBCLASS = 0x42;
    public static final int ADB_INTERFACE_PROTOCOL = 0x01;

    private static final int MAX_BULK_CHUNK = 16 * 1024; // 16 KiB (aligned to 512B/1024B max packet)
    private static final int DEFAULT_WRITE_TIMEOUT_MS = 5_000;

    public static final class UsbAdbDevice {
        public final UsbDevice device;
        public final String label;
        public final boolean hasPermission;

        public UsbAdbDevice(UsbDevice device, String label, boolean hasPermission) {
            this.device = device;
            this.label = label != null ? label : "";
            this.hasPermission = hasPermission;
        }
    }

    private static final class AdbEndpoints {
        final UsbInterface usbInterface;
        final UsbEndpoint inEndpoint;
        final UsbEndpoint outEndpoint;

        AdbEndpoints(UsbInterface usbInterface, UsbEndpoint inEndpoint, UsbEndpoint outEndpoint) {
            this.usbInterface = usbInterface;
            this.inEndpoint = inEndpoint;
            this.outEndpoint = outEndpoint;
        }
    }

    private final UsbDeviceConnection connection;
    private final UsbInterface adbInterface;
    private final UsbEndpoint endpointIn;
    private final UsbEndpoint endpointOut;
    private final String displayTarget;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile int soTimeoutMs = 0;

    private final InputStream inputStream;
    private final OutputStream outputStream;

    private UsbAdbTransport(
            UsbDeviceConnection connection,
            UsbInterface adbInterface,
            UsbEndpoint endpointIn,
            UsbEndpoint endpointOut,
            String displayTarget
    ) {
        this.connection = connection;
        this.adbInterface = adbInterface;
        this.endpointIn = endpointIn;
        this.endpointOut = endpointOut;
        this.displayTarget = displayTarget;
        this.inputStream = new UsbBulkInputStream();
        this.outputStream = new UsbBulkOutputStream();
    }

    /**
     * Enumerate all currently attached USB devices exposing an Android ADB interface.
     */
    public static List<UsbAdbDevice> findDevices(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        UsbManager usbManager = (UsbManager) context.getApplicationContext().getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            return Collections.emptyList();
        }
        Map<String, UsbDevice> deviceMap = usbManager.getDeviceList();
        if (deviceMap == null || deviceMap.isEmpty()) {
            return Collections.emptyList();
        }

        List<UsbAdbDevice> results = new ArrayList<>();
        for (UsbDevice dev : deviceMap.values()) {
            if (dev != null && findAdbEndpoints(dev) != null) {
                String label = buildDeviceLabel(dev);
                boolean hasPerm = usbManager.hasPermission(dev);
                results.add(new UsbAdbDevice(dev, label, hasPerm));
            }
        }
        results.sort(Comparator.comparing(d -> d.label, String.CASE_INSENSITIVE_ORDER));
        return results;
    }

    /**
     * Request Android USB Host permission for the given device via broadcast PendingIntent.
     */
    public static void requestPermission(Context context, UsbDevice device, String action) {
        if (context == null || device == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        UsbManager usbManager = (UsbManager) appCtx.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            return;
        }
        String effAction = (action != null && !action.trim().isEmpty())
                ? action.trim()
                : (appCtx.getPackageName() + ".USB_PERMISSION");

        // Explicit package is required on Android 14+ (API 34+) when using FLAG_MUTABLE
        Intent intent = new Intent(effAction);
        intent.setPackage(appCtx.getPackageName());

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getBroadcast(appCtx, device.getDeviceId(), intent, flags);
        usbManager.requestPermission(device, pendingIntent);
    }

    /**
     * Open and claim the ADB bulk interface on a permitted USB device.
     */
    public static UsbAdbTransport open(Context context, UsbDevice device) throws IOException {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        if (device == null) {
            throw new IllegalArgumentException("device must not be null");
        }
        UsbManager usbManager = (UsbManager) context.getApplicationContext().getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            throw new IOException("系统不支持 USB Host 服务");
        }
        AdbEndpoints eps = findAdbEndpoints(device);
        if (eps == null) {
            throw new IOException("该 USB 设备未开启 ADB 调试接口");
        }
        if (!usbManager.hasPermission(device)) {
            throw new IOException("尚未授予该 USB 设备的访问权限");
        }
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            throw new IOException("无法打开 USB 设备连接");
        }
        if (!conn.claimInterface(eps.usbInterface, true)) {
            conn.close();
            throw new IOException("无法占用 USB ADB 接口（可能被其他应用占用）");
        }
        return new UsbAdbTransport(
                conn,
                eps.usbInterface,
                eps.inEndpoint,
                eps.outEndpoint,
                "USB:" + buildDeviceLabel(device)
        );
    }

    @Override
    public InputStream getInputStream() throws IOException {
        if (closed.get()) {
            throw new IOException("USB ADB transport is closed");
        }
        return inputStream;
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        if (closed.get()) {
            throw new IOException("USB ADB transport is closed");
        }
        return outputStream;
    }

    @Override
    public void setSoTimeout(int timeoutMs) {
        this.soTimeoutMs = Math.max(0, timeoutMs);
    }

    @Override
    public boolean supportsTlsUpgrade() {
        return false;
    }

    @Override
    public String getDisplayTarget() {
        return displayTarget;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            connection.releaseInterface(adbInterface);
        } catch (Throwable ignored) {}
        try {
            connection.close();
        } catch (Throwable ignored) {}
    }

    private static AdbEndpoints findAdbEndpoints(UsbDevice device) {
        int ifaceCount = device.getInterfaceCount();
        for (int i = 0; i < ifaceCount; i++) {
            UsbInterface iface = device.getInterface(i);
            if (iface == null) {
                continue;
            }
            if (iface.getInterfaceClass() == ADB_INTERFACE_CLASS
                    && iface.getInterfaceSubclass() == ADB_INTERFACE_SUBCLASS
                    && iface.getInterfaceProtocol() == ADB_INTERFACE_PROTOCOL) {
                UsbEndpoint epIn = null;
                UsbEndpoint epOut = null;
                int epCount = iface.getEndpointCount();
                for (int e = 0; e < epCount; e++) {
                    UsbEndpoint ep = iface.getEndpoint(e);
                    if (ep != null && ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.getDirection() == UsbConstants.USB_DIR_IN && epIn == null) {
                            epIn = ep;
                        } else if (ep.getDirection() == UsbConstants.USB_DIR_OUT && epOut == null) {
                            epOut = ep;
                        }
                    }
                }
                if (epIn != null && epOut != null) {
                    return new AdbEndpoints(iface, epIn, epOut);
                }
            }
        }
        return null;
    }

    private static String buildDeviceLabel(UsbDevice device) {
        String manufacturer = "";
        String product = "";
        try {
            if (device.getManufacturerName() != null) {
                manufacturer = device.getManufacturerName().trim();
            }
            if (device.getProductName() != null) {
                product = device.getProductName().trim();
            }
        } catch (Throwable ignored) {}

        if (!product.isEmpty() && !manufacturer.isEmpty()) {
            if (product.toLowerCase(Locale.US).startsWith(manufacturer.toLowerCase(Locale.US))) {
                return product;
            }
            return manufacturer + " " + product;
        }
        if (!product.isEmpty()) {
            return product;
        }
        if (!manufacturer.isEmpty()) {
            return manufacturer + String.format(Locale.US, " (%04X:%04X)", device.getVendorId(), device.getProductId());
        }
        return String.format(Locale.US, "USB %04X:%04X", device.getVendorId(), device.getProductId());
    }

    private final class UsbBulkInputStream extends InputStream {
        private final byte[] rxBuf;
        private int rxPos = 0;
        private int rxLimit = 0;

        UsbBulkInputStream() {
            int maxPacket = Math.max(64, endpointIn.getMaxPacketSize());
            int aligned = Math.max(maxPacket, (MAX_BULK_CHUNK / maxPacket) * maxPacket);
            this.rxBuf = new byte[aligned];
        }

        private int refill() throws IOException {
            while (!closed.get()) {
                int timeout = soTimeoutMs;
                int n = connection.bulkTransfer(endpointIn, rxBuf, rxBuf.length, timeout);
                if (n > 0) {
                    rxPos = 0;
                    rxLimit = n;
                    return n;
                }
                if (n == 0) {
                    // Ignore zero-length USB packets and continue reading
                    continue;
                }
                if (closed.get()) {
                    return -1;
                }
                if (timeout > 0) {
                    throw new SocketTimeoutException("USB ADB read timed out after " + timeout + " ms");
                }
                return -1;
            }
            return -1;
        }

        @Override
        public int read() throws IOException {
            if (rxPos >= rxLimit) {
                if (refill() < 0) {
                    return -1;
                }
            }
            return rxBuf[rxPos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return 0;
            }
            if (rxPos >= rxLimit) {
                if (refill() < 0) {
                    return -1;
                }
            }
            int toCopy = Math.min(len, rxLimit - rxPos);
            System.arraycopy(rxBuf, rxPos, b, off, toCopy);
            rxPos += toCopy;
            return toCopy;
        }

        @Override
        public void close() {
            UsbAdbTransport.this.close();
        }
    }

    private final class UsbBulkOutputStream extends OutputStream {
        private final byte[] singleByte = new byte[1];

        @Override
        public void write(int b) throws IOException {
            singleByte[0] = (byte) b;
            write(singleByte, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return;
            }
            if (closed.get()) {
                throw new IOException("USB ADB transport is closed");
            }

            // Android adbd over USB expects the 24-byte ADB header and payload in separate bulk transfers
            if (len >= AdbProtocol.HEADER_SIZE) {
                ByteBuffer hdr = ByteBuffer.wrap(b, off, AdbProtocol.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
                int command = hdr.getInt(0);
                int dataLength = hdr.getInt(12);
                int magic = hdr.getInt(20);
                if (magic == (command ^ 0xffffffff) && dataLength >= 0
                        && (AdbProtocol.HEADER_SIZE + dataLength) == len) {
                    sendBulk(b, off, AdbProtocol.HEADER_SIZE);
                    if (dataLength > 0) {
                        sendBulk(b, off + AdbProtocol.HEADER_SIZE, dataLength);
                    }
                    return;
                }
            }

            sendBulk(b, off, len);
        }

        private void sendBulk(byte[] data, int offset, int length) throws IOException {
            int pos = offset;
            int remaining = length;
            int writeTimeout = soTimeoutMs > 0 ? soTimeoutMs : DEFAULT_WRITE_TIMEOUT_MS;
            while (remaining > 0) {
                if (closed.get()) {
                    throw new IOException("USB ADB transport is closed");
                }
                int chunk = Math.min(remaining, MAX_BULK_CHUNK);
                int written = connection.bulkTransfer(endpointOut, data, pos, chunk, writeTimeout);
                if (written < 0) {
                    throw new IOException("USB ADB bulk write failed (device disconnected or timed out)");
                }
                if (written == 0) {
                    throw new IOException("USB ADB bulk write returned 0 bytes");
                }
                pos += written;
                remaining -= written;
            }
        }

        @Override
        public void close() {
            UsbAdbTransport.this.close();
        }
    }
}
