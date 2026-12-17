package com.raozh.apkinstaller;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A shell on the head unit's own adbd ("ADB over network", 127.0.0.1:5555), ported from DiPlay's
 * LocalAdb.kt. The Changan head unit puts a password prompt in front of the interactive shell
 * (adb36987), so commands go through {@link #shellWithPassword}. File transfer to
 * /data/local/tmp uses adbd's binary-safe "sync:" service ({@link #push}), which bypasses the
 * interactive shell entirely and therefore does not care about the password prompt.
 */
final class LocalAdb implements Closeable {
    enum Access { READY, NOT_APPROVED, UNREACHABLE, UNSUPPORTED }

    interface ProgressListener {
        void onProgress(long sent, long total);
    }

    static final class PushResult {
        final boolean ok;
        final String message;

        PushResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final int APPROVAL_TIMEOUT_MS = 60_000;
    private static final int APPROVAL_RECHECK_MS = 1_000;
    private static final int MAX_COMMAND_TIMEOUT_MS = 180_000;
    private static final int SYNC_CHUNK = 64 * 1024;
    /** How long to wait for the device's sync service to finish writing and reply. */
    private static final int SYNC_REPLY_TIMEOUT_MS = 120_000;
    private static final byte[] EMPTY = new byte[0];

    private final KeyPair key;
    private final String host;
    private final int port;

    private Socket socket;
    private InputStream input;
    private OutputStream output;
    private int nextStreamId = 1;

    LocalAdb(KeyPair key) {
        this(key, "127.0.0.1", 5555);
    }

    LocalAdb(KeyPair key, String host, int port) {
        this.key = key;
        this.host = host;
        this.port = port;
    }

    synchronized Access connect(boolean mayAsk) {
        if (socket != null && !socket.isClosed()) return Access.READY;
        Access last = Access.UNREACHABLE;
        for (String target : candidateHosts()) {
            for (int targetPort : candidatePorts()) {
                Access result = connectTo(target, targetPort, mayAsk);
                if (result == Access.READY) return Access.READY;
                if (result == Access.NOT_APPROVED || result == Access.UNSUPPORTED) last = result;
            }
        }
        return last;
    }

    private List<String> candidateHosts() {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add(host);
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface network = interfaces.nextElement();
                    Enumeration<InetAddress> addresses = network.getInetAddresses();
                    while (addresses.hasMoreElements()) {
                        InetAddress address = addresses.nextElement();
                        if (address instanceof Inet4Address && !address.isLoopbackAddress()
                                && address.isSiteLocalAddress()) {
                            String value = address.getHostAddress();
                            if (value != null && !value.isEmpty()) hosts.add(value);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(hosts);
    }

    private List<Integer> candidatePorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(port);
        try {
            Process process = Runtime.getRuntime().exec(new String[]{"getprop", "service.adb.tcp.port"});
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            InputStream in = process.getInputStream();
            byte[] buf = new byte[128];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            process.waitFor();
            String value = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            int parsed = Integer.parseInt(value);
            if (parsed >= 1 && parsed <= 65535) ports.add(parsed);
        } catch (Exception ignored) {
        }
        return new ArrayList<>(ports);
    }

    private Access connectTo(String target, int targetPort, boolean mayAsk) {
        closeQuietly();
        try {
            Socket opened = new Socket();
            opened.connect(new InetSocketAddress(target, targetPort), CONNECT_TIMEOUT_MS);
            opened.setSoTimeout(READ_TIMEOUT_MS);
            opened.setTcpNoDelay(true);
            socket = opened;
            input = new BufferedInputStream(opened.getInputStream());
            output = opened.getOutputStream();
            send(new AdbPacket(AdbPacket.CNXN, AdbPacket.VERSION, AdbPacket.MAX_PAYLOAD,
                    "host::\u0000".getBytes(StandardCharsets.UTF_8)));
            Access result = handshake(mayAsk);
            if (result != Access.READY) closeQuietly();
            return result;
        } catch (SocketTimeoutException e) {
            closeQuietly();
            return mayAsk ? Access.NOT_APPROVED : Access.UNREACHABLE;
        } catch (IOException e) {
            closeQuietly();
            return Access.UNREACHABLE;
        }
    }

    private Access handshake(boolean mayAsk) throws IOException {
        AdbPacket packet = receive();
        if (packet.command == AdbPacket.STLS) return Access.UNSUPPORTED;
        if (packet.command == AdbPacket.CNXN) return Access.READY;
        if (packet.command != AdbPacket.AUTH || packet.arg0 != AdbPacket.AUTH_TOKEN) {
            return Access.UNREACHABLE;
        }
        byte[] signature;
        try {
            signature = AdbKeys.sign(packet.payload, key.getPrivate());
        } catch (Exception e) {
            return Access.UNREACHABLE;
        }
        send(new AdbPacket(AdbPacket.AUTH, AdbPacket.AUTH_SIGNATURE, 0, signature));
        packet = receive();
        if (packet.command == AdbPacket.CNXN) return Access.READY;
        if (!mayAsk) return Access.NOT_APPROVED;
        byte[] publicKey;
        try {
            publicKey = AdbKeys.publicKeyMessage(key.getPublic());
        } catch (Exception e) {
            return Access.NOT_APPROVED;
        }
        send(new AdbPacket(AdbPacket.AUTH, AdbPacket.AUTH_PUBLIC_KEY, 0, publicKey));
        return awaitApproval();
    }

    private Access awaitApproval() throws IOException {
        InputStream pendingInput = input;
        long deadline = System.nanoTime() + APPROVAL_TIMEOUT_MS * 1_000_000L;
        socket.setSoTimeout(APPROVAL_RECHECK_MS);
        try {
            while (System.nanoTime() < deadline) {
                pendingInput.mark(AdbPacket.MAX_PAYLOAD + 24);
                try {
                    AdbPacket packet = receive();
                    return packet.command == AdbPacket.CNXN ? Access.READY : Access.NOT_APPROVED;
                } catch (SocketTimeoutException e) {
                    pendingInput.reset();
                    // Some units keep the approved key but do not wake the original connection;
                    // probe again with the saved key only, no dialog.
                    LocalAdb probe = new LocalAdb(key, host, port);
                    try {
                        if (probe.connect(false) == Access.READY) {
                            closeQuietly();
                            return connect(false);
                        }
                    } finally {
                        probe.close();
                    }
                }
            }
            return Access.NOT_APPROVED;
        } finally {
            try {
                socket.setSoTimeout(READ_TIMEOUT_MS);
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ shell (password prompt)

    /**
     * Runs [command] through the password-prompt interactive shell and returns the cleaned output
     * of the command, or null if the link failed. Same sequence as DiPlay's
     * LocalAdb.shellWithPassword(): probe `shell:&lt;password&gt;`, open an interactive shell, type
     * the password, then bracket the command output with sentinel echoes.
     */
    synchronized String shellWithPassword(String command, String password, int readTimeoutMillis) {
        try {
            if ((socket == null || socket.isClosed()) && connect(false) != Access.READY) return null;
            if (readTimeoutMillis < 1) readTimeoutMillis = 1;
            if (readTimeoutMillis > MAX_COMMAND_TIMEOUT_MS) readTimeoutMillis = MAX_COMMAND_TIMEOUT_MS;

            openAndCloseShell(password, 500);
            int remote = 0;
            int local = nextStreamId++;
            StringBuilder text = new StringBuilder();
            socket.setSoTimeout(4_000);
            send(new AdbPacket(AdbPacket.OPEN, local, 0, "shell:\u0000".getBytes(StandardCharsets.UTF_8)));
            long openDeadline = System.currentTimeMillis() + 4_000;
            while (remote == 0 && System.currentTimeMillis() < openDeadline) {
                AdbPacket packet = receive();
                if (packet.command == AdbPacket.OKAY && packet.arg1 == local) {
                    remote = packet.arg0;
                } else if (packet.command == AdbPacket.CLSE && packet.arg1 == local) {
                    return null;
                }
            }
            if (remote == 0) return null;
            send(new AdbPacket(AdbPacket.WRTE, local, remote,
                    (password + "\n").getBytes(StandardCharsets.UTF_8)));
            Thread.sleep(1_200);
            readInto(local, text, 800);
            send(new AdbPacket(AdbPacket.WRTE, local, remote, "id\n".getBytes(StandardCharsets.UTF_8)));
            Thread.sleep(700);
            readInto(local, text, 800);

            String begin = "__CARADB_BEGIN_" + System.nanoTime() + "__";
            String sentinel = "__CARADB_END_" + System.nanoTime() + "__";
            String sentinelTyped = breakMarker(sentinel);
            // Split the marker in the typed command with "" so the terminal's echo of the input
            // never contains the contiguous marker; only the shell's actual output does.
            send(new AdbPacket(AdbPacket.WRTE, local, remote,
                    ("echo " + breakMarker(begin) + "\n").getBytes(StandardCharsets.UTF_8)));
            long beginDeadline = System.currentTimeMillis() + 2_000;
            while (System.currentTimeMillis() < beginDeadline && text.indexOf(begin) < 0) {
                readInto(local, text, 100);
            }
            readInto(local, text, 100);
            send(new AdbPacket(AdbPacket.WRTE, local, remote,
                    (command + "; echo " + sentinelTyped + "\n").getBytes(StandardCharsets.UTF_8)));
            long deadline = System.currentTimeMillis() + readTimeoutMillis;
            while (System.currentTimeMillis() < deadline && text.indexOf(sentinel) < 0) {
                readInto(local, text, 300);
            }
            try {
                send(new AdbPacket(AdbPacket.WRTE, local, remote, "exit\n".getBytes(StandardCharsets.UTF_8)));
            } catch (Exception ignored) {
            }
            try {
                send(new AdbPacket(AdbPacket.CLSE, local, remote, EMPTY));
            } catch (Exception ignored) {
            }
            String raw = text.toString();
            try {
                socket.setSoTimeout(READ_TIMEOUT_MS);
            } catch (Exception ignored) {
            }
            return extractOutput(raw, begin, sentinel, command, sentinelTyped, password);
        } catch (IOException e) {
            closeQuietly();
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Turns `__CARADB_END_123__` into `__CARADB""_END_123__` for use in the typed command. */
    private static String breakMarker(String marker) {
        int index = marker.indexOf('_');
        if (index < 0) return marker;
        return marker.substring(0, index + 1) + "\"\"" + marker.substring(index + 1);
    }

    /** Cuts the region between the begin/end sentinels, drops the echoed command line, cleans noise. */
    static String extractOutput(String raw, String begin, String sentinel, String command,
                                String sentinelTyped, String password) {
        int b = raw.indexOf(begin);
        String body;
        if (b >= 0) {
            int e = raw.indexOf(sentinel, b + begin.length());
            body = e >= 0 ? raw.substring(b + begin.length(), e) : raw.substring(b + begin.length());
        } else {
            body = raw;
        }
        body = dropEchoedCommand(body, command + "; echo " + sentinelTyped);
        return cleanShellOutput(body, password);
    }

    /**
     * Removes the PTY echo of the typed command line. The echo may be wrapped at the terminal
     * width, so the match is done on the text with CR/LF stripped and then mapped back to the
     * original offsets, keeping the real output's line breaks intact.
     */
    private static String dropEchoedCommand(String body, String typed) {
        StringBuilder squash = new StringBuilder(body.length());
        int[] map = new int[body.length()];
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\r' || c == '\n') continue;
            map[squash.length()] = i;
            squash.append(c);
        }
        int pos = squash.indexOf(typed);
        if (pos < 0) return body;
        int after = pos + typed.length();
        if (after >= squash.length()) return "";
        int from = map[after] + 1;
        return from >= body.length() ? "" : body.substring(from);
    }

    /** Drops prompt/echo noise and ANSI escapes, keeping only command output lines. */
    private static String cleanShellOutput(String raw, String password) {
        String text = raw.replace("\r", "");
        text = text.replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "");
        text = text.replaceAll("\u001B\\][^\u0007]*\u0007", "");
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.contains("__CARADB")) continue;
            if (t.contains("echo ")) continue;
            if (password != null && password.length() >= 4 && t.contains(password)) continue;
            if (t.endsWith("$") || t.endsWith("#")) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString().trim();
    }

    /** Opens `shell:&lt;payload&gt;`, reads for [readMillis], then closes it (auth probe step). */
    private void openAndCloseShell(String payload, long readMillis) throws IOException {
        int local = nextStreamId++;
        send(new AdbPacket(AdbPacket.OPEN, local, 0,
                ("shell:" + payload + "\u0000").getBytes(StandardCharsets.UTF_8)));
        int remote = 0;
        long deadline = System.currentTimeMillis() + readMillis;
        socket.setSoTimeout(200);
        while (System.currentTimeMillis() < deadline) {
            try {
                AdbPacket packet = receive();
                if (packet.command == AdbPacket.OKAY && packet.arg1 == local) {
                    remote = packet.arg0;
                } else if (packet.command == AdbPacket.WRTE && packet.arg1 == local) {
                    send(new AdbPacket(AdbPacket.OKAY, local, packet.arg0, EMPTY));
                } else if (packet.command == AdbPacket.CLSE && packet.arg1 == local) {
                    return;
                }
            } catch (SocketTimeoutException e) {
                // keep reading until the window closes
            }
        }
        if (remote != 0) {
            try {
                send(new AdbPacket(AdbPacket.CLSE, local, remote, EMPTY));
            } catch (IOException ignored) {
            }
        }
    }

    /** Reads whatever the interactive shell printed in [millis] into [into]. */
    private void readInto(int local, StringBuilder into, long millis) {
        long deadline = System.currentTimeMillis() + millis;
        try {
            socket.setSoTimeout(150);
        } catch (Exception ignored) {
            return;
        }
        while (System.currentTimeMillis() < deadline) {
            try {
                AdbPacket packet = receive();
                if (packet.command == AdbPacket.WRTE && packet.arg1 == local) {
                    into.append(new String(packet.payload, StandardCharsets.UTF_8));
                    send(new AdbPacket(AdbPacket.OKAY, local, packet.arg0, EMPTY));
                } else if (packet.command == AdbPacket.CLSE && packet.arg1 == local) {
                    return;
                }
            } catch (SocketTimeoutException e) {
                // nothing this slice
            } catch (IOException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ push (sync: service)

    /**
     * Binary-safe adb push to [remotePath] (running as the shell user on the device) through
     * adbd's "sync:" service — the same channel `adb push` uses. Protocol (AOSP file_sync_service):
     *   OPEN "sync:" -> OKAY
     *   "SEND" + len + "path,420"            (mode 420 = 0644)
     *   "DATA" + len + bytes  (x N, no per-chunk reply)
     *   "DONE" + mtime                        -> WRTE "OKAY" + 0  or  "FAIL" + len + reason
     */
    synchronized PushResult push(String remotePath, File localFile, ProgressListener listener) {
        if (socket == null || socket.isClosed()) {
            if (connect(false) != Access.READY) return new PushResult(false, "adb 未连接");
        }
        long total = localFile.length();
        if (total <= 0) return new PushResult(false, "本地文件为空");
        int local = nextStreamId++;
        try {
            socket.setSoTimeout(READ_TIMEOUT_MS);
            send(new AdbPacket(AdbPacket.OPEN, local, 0, "sync:\u0000".getBytes(StandardCharsets.UTF_8)));
            int remote = 0;
            long openDeadline = System.currentTimeMillis() + 10_000;
            while (remote == 0 && System.currentTimeMillis() < openDeadline) {
                AdbPacket packet = receive();
                if (packet.command == AdbPacket.OKAY && packet.arg1 == local) {
                    remote = packet.arg0;
                } else if (packet.command == AdbPacket.CLSE && packet.arg1 == local) {
                    return new PushResult(false, "adbd 拒绝了 sync 服务");
                }
            }
            if (remote == 0) return new PushResult(false, "打开 sync 服务超时");

            String spec = remotePath + ",420";
            byte[] specBytes = spec.getBytes(StandardCharsets.UTF_8);
            byte[] sendHead = new byte[8 + specBytes.length];
            System.arraycopy("SEND".getBytes(StandardCharsets.US_ASCII), 0, sendHead, 0, 4);
            putLe32(sendHead, 4, specBytes.length);
            System.arraycopy(specBytes, 0, sendHead, 8, specBytes.length);
            send(new AdbPacket(AdbPacket.WRTE, local, remote, sendHead));

            byte[] buf = new byte[SYNC_CHUNK];
            long sent = 0;
            long lastReport = 0;
            try (InputStream in = new FileInputStream(localFile)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    byte[] payload = new byte[8 + n];
                    System.arraycopy("DATA".getBytes(StandardCharsets.US_ASCII), 0, payload, 0, 4);
                    putLe32(payload, 4, n);
                    System.arraycopy(buf, 0, payload, 8, n);
                    send(new AdbPacket(AdbPacket.WRTE, local, remote, payload));
                    sent += n;
                    long now = System.currentTimeMillis();
                    if (listener != null && (now - lastReport >= 120 || sent >= total)) {
                        lastReport = now;
                        listener.onProgress(sent, total);
                    }
                }
            }
            if (sent != total) return new PushResult(false, "读取本地文件中断（" + sent + "/" + total + " 字节）");
            byte[] done = new byte[8];
            System.arraycopy("DONE".getBytes(StandardCharsets.US_ASCII), 0, done, 0, 4);
            putLe32(done, 4, (int) (localFile.lastModified() / 1000L));
            send(new AdbPacket(AdbPacket.WRTE, local, remote, done));

            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            socket.setSoTimeout(SYNC_REPLY_TIMEOUT_MS);
            while (true) {
                AdbPacket packet = receive();
                if (packet.command == AdbPacket.OKAY) continue; // transport ack of our WRTE packets
                if (packet.command == AdbPacket.WRTE && packet.arg1 == local) {
                    reply.write(packet.payload);
                    send(new AdbPacket(AdbPacket.OKAY, local, packet.arg0, EMPTY));
                    byte[] r = reply.toByteArray();
                    if (r.length >= 8) {
                        String id = new String(r, 0, 4, StandardCharsets.US_ASCII);
                        int len = getLe32(r, 4);
                        boolean isOkay = "OKAY".equals(id);
                        boolean isFail = "FAIL".equals(id);
                        if ((isOkay || isFail) && r.length >= 8 + len) {
                            String msg = isOkay
                                    ? ("sync 推送完成，共 " + total + " 字节")
                                    : ("sync 失败: " + new String(r, 8, len, StandardCharsets.UTF_8));
                            finishSyncStream(local, remote);
                            socket.setSoTimeout(READ_TIMEOUT_MS);
                            return new PushResult(isOkay, msg);
                        }
                    }
                } else if (packet.command == AdbPacket.CLSE && packet.arg1 == local) {
                    socket.setSoTimeout(READ_TIMEOUT_MS);
                    return new PushResult(false, "sync 流被对端关闭");
                }
            }
        } catch (IOException e) {
            closeQuietly();
            return new PushResult(false, "IO 错误: " + e.getMessage());
        } finally {
            try {
                if (socket != null) socket.setSoTimeout(READ_TIMEOUT_MS);
            } catch (Exception ignored) {
            }
        }
    }

    private void finishSyncStream(int local, int remote) {
        try {
            send(new AdbPacket(AdbPacket.WRTE, local, remote, "QUIT".getBytes(StandardCharsets.US_ASCII)));
        } catch (IOException ignored) {
        }
        try {
            send(new AdbPacket(AdbPacket.CLSE, local, remote, EMPTY));
        } catch (IOException ignored) {
        }
    }

    private static void putLe32(byte[] target, int offset, int value) {
        target[offset] = (byte) (value & 0xff);
        target[offset + 1] = (byte) ((value >>> 8) & 0xff);
        target[offset + 2] = (byte) ((value >>> 16) & 0xff);
        target[offset + 3] = (byte) ((value >>> 24) & 0xff);
    }

    private static int getLe32(byte[] source, int offset) {
        return (source[offset] & 0xff)
                | ((source[offset + 1] & 0xff) << 8)
                | ((source[offset + 2] & 0xff) << 16)
                | ((source[offset + 3] & 0xff) << 24);
    }

    // ------------------------------------------------------------------ transport

    private void send(AdbPacket packet) throws IOException {
        OutputStream out = output;
        if (out == null) throw new IOException("not connected");
        out.write(packet.encode());
        out.flush();
    }

    private AdbPacket receive() throws IOException {
        InputStream in = input;
        if (in == null) throw new IOException("not connected");
        return AdbPacket.read(in);
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        input = null;
        output = null;
        nextStreamId = 1;
    }
}
