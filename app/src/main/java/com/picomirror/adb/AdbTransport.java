package com.picomirror.adb;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Abstract bidirectional byte transport for {@link AdbConnection}
 * (implemented by USB Host bulk transport or custom transports).
 */
public interface AdbTransport extends Closeable {

    InputStream getInputStream() throws IOException;

    OutputStream getOutputStream() throws IOException;

    void setSoTimeout(int timeoutMs) throws IOException;

    boolean supportsTlsUpgrade();

    String getDisplayTarget();

    @Override
    void close() throws IOException;
}
