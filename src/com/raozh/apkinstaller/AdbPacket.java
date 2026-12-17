package com.raozh.apkinstaller;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One ADB message: a 24-byte little-endian header followed by its payload. (Port of DiPlay AdbPacket.kt) */
final class AdbPacket {
    static final int CNXN = 0x4e584e43;
    static final int AUTH = 0x48545541;
    static final int OPEN = 0x4e45504f;
    static final int OKAY = 0x59414b4f;
    static final int CLSE = 0x45534c43;
    static final int WRTE = 0x45545257;
    static final int STLS = 0x534c5453;

    static final int VERSION = 0x01000000;
    static final int MAX_PAYLOAD = 256 * 1024;
    static final int AUTH_TOKEN = 1;
    static final int AUTH_SIGNATURE = 2;
    static final int AUTH_PUBLIC_KEY = 3;
    private static final int HEADER_BYTES = 24;

    final int command;
    final int arg0;
    final int arg1;
    final byte[] payload;

    AdbPacket(int command, int arg0, int arg1, byte[] payload) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.payload = payload == null ? new byte[0] : payload;
    }

    byte[] encode() {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + payload.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(command);
        buffer.putInt(arg0);
        buffer.putInt(arg1);
        buffer.putInt(payload.length);
        int sum = 0;
        for (byte b : payload) sum += (b & 0xff);
        buffer.putInt(sum);
        buffer.putInt(~command);
        buffer.put(payload);
        return buffer.array();
    }

    static AdbPacket read(InputStream input) throws IOException {
        byte[] header = readFully(input, HEADER_BYTES);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buffer.getInt();
        int arg0 = buffer.getInt();
        int arg1 = buffer.getInt();
        int length = buffer.getInt();
        buffer.getInt(); // payload sum
        if (buffer.getInt() != ~command || length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("bad ADB header");
        }
        return new AdbPacket(command, arg0, arg1, readFully(input, length));
    }

    private static byte[] readFully(InputStream input, int count) throws IOException {
        byte[] bytes = new byte[count];
        int offset = 0;
        while (offset < count) {
            int read = input.read(bytes, offset, count - offset);
            if (read < 0) throw new EOFException("ADB stream ended");
            offset += read;
        }
        return bytes;
    }
}
