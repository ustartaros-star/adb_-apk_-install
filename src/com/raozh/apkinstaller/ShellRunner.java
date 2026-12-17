package com.raozh.apkinstaller;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Port of DiPlay's AdbWifiBootstrap: temporarily enable ADB over TCP on the head unit by
 *   settings put global adb_enabled 1;
 *   setprop service.adb.tcp.port 5555;
 *   setprop ctl.restart adbd
 * Only writes service.* (lost on reboot), never persist.*.
 * Tries su first, then plain sh (same fallback DiPlay uses).
 */
final class ShellRunner {
    static final int ADB_PORT = 5555;

    private static final String[] SU_CANDIDATES = {
            "su", "/system/bin/su", "/system/xbin/su", "tclsu", "tclroot", "daemonsu", "kingroot",
            "/system/bin/tclsu", "/system/xbin/tclsu", "/system/bin/tclroot",
            "/sbin/su", "/vendor/bin/su", "/data/local/tmp/su", "/data/local/bin/su", "/su/bin/su",
    };

    private static String workingSu;
    private static boolean suChecked;

    private ShellRunner() {}

    static boolean portOpen(int timeoutMs) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", ADB_PORT), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean awaitPort(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (portOpen(400)) return true;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return portOpen(300);
    }

    /** Runs a command line, optionally feeding the car password as stdin, and returns its output. */
    static String run(String[] command, String password, long timeoutMs) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            process = builder.start();
            if (password != null && !password.isEmpty()) {
                try {
                    OutputStream os = process.getOutputStream();
                    os.write((password + "\n").getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (Exception ignored) {
                }
            }
            final Process proc = process;
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream in = proc.getInputStream()) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) output.write(buf, 0, n);
                    } catch (Exception ignored) {
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroy();
                try {
                    process.waitFor(500, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
            }
            reader.join(500);
            return output.toString("UTF-8").trim();
        } catch (Exception e) {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    /** Finds the first su-like binary that yields uid=0 for `id`; caches the result. */
    static synchronized String findSu(String password) {
        if (suChecked) return workingSu;
        suChecked = true;
        for (String candidate : SU_CANDIDATES) {
            String out = run(new String[]{candidate, "-c", "id"}, password, 2500);
            if (out != null && out.contains("uid=0")) {
                workingSu = candidate;
                break;
            }
        }
        return workingSu;
    }

    /**
     * DiPlay AdbWifiBootstrap.enable(): try su (with password on stdin), then sh, and check that
     * port 5555 accepts connections. Returns a human-readable log of what was attempted.
     */
    static String bootstrap(String password, long waitMs) {
        String script = "settings put global adb_enabled 1; "
                + "setprop service.adb.tcp.port " + ADB_PORT + "; "
                + "setprop ctl.restart adbd";
        StringBuilder log = new StringBuilder();
        String su = findSu(password);
        if (su != null) {
            String out = run(new String[]{su, "-c", script}, password, 8000);
            log.append(su).append(" -c ... => ").append(shorten(out)).append('\n');
            if (awaitPort(waitMs)) return log.toString();
        } else {
            log.append("未找到可用 su（允许列表里没有本应用或未 root）\n");
        }
        String out = run(new String[]{"sh", "-c", script}, password, 8000);
        log.append("sh -c ... => ").append(shorten(out));
        awaitPort(waitMs);
        return log.toString();
    }

    /** Runs [script] as root when possible, else through sh. Returns null only if the process could not start. */
    static String runWithRoot(String script, String password) {
        String su = findSu(password);
        if (su != null) {
            String out = run(new String[]{su, "-c", script}, password, 8000);
            if (out != null) return out;
        }
        return run(new String[]{"sh", "-c", script}, password, 8000);
    }

    private static String shorten(String s) {
        if (s == null) return "(null)";
        String t = s.replace('\n', ' ');
        return t.length() > 220 ? t.substring(0, 220) + "…" : (t.isEmpty() ? "(no output)" : t);
    }
}
