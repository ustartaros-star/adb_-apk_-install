package com.raozh.apkinstaller;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local HTTP page for uploading an APK from the phone (Safari / Chrome, no app needed).
 * Ported from DiPlay's ThemeUploadServer.kt (same token / raw PUT body / HTML page pattern), with
 * only the upload + status routes this tool needs:
 *
 *   GET /?t=TOKEN            upload page
 *   GET /status?t=TOKEN      {"ok":true,"state":"...","text":"..."} car-side progress
 *   PUT /upload?t=TOKEN&name=xxx.apk.1   raw APK body -> app's files/upload.apk
 */
final class UploadServer {
    interface Listener {
        void onLog(String message);

        void onUploadProgress(String name, long received, long total);

        void onUploadFinished(String originalName, File file, long size, String md5, long costMs);

        void onUploadFailed(String reason);

        /** False while the car is still pushing/installing the previous upload. */
        boolean canAcceptUpload();

        String statusState();

        String statusText();
    }

    static final int PREFERRED_PORT = 8090;
    private static final int PORT_TRIES = 11;
    private static final long MAX_BODY_BYTES = 512L * 1024 * 1024;

    private final Context context;
    private final String token;
    private final Listener listener;
    private final AtomicBoolean uploading = new AtomicBoolean(false);

    private volatile int port;
    private volatile boolean isRunning;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    UploadServer(Context context, String token, Listener listener) {
        this.context = context.getApplicationContext();
        this.token = token;
        this.listener = listener;
    }

    int port() {
        return port;
    }

    boolean isRunning() {
        return isRunning;
    }

    String token() {
        return token;
    }

    static String newToken() {
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return sb.toString();
    }

    /** Binds the first free port in [PREFERRED_PORT, PREFERRED_PORT+10]. */
    int start() throws IOException {
        if (isRunning) return port;
        IOException lastError = null;
        for (int candidate = PREFERRED_PORT; candidate < PREFERRED_PORT + PORT_TRIES; candidate++) {
            ServerSocket socket = new ServerSocket();
            try {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(candidate), 8);
                serverSocket = socket;
                port = candidate;
                isRunning = true;
                acceptThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop();
                    }
                }, "apk-upload-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
                log("服务已启动，端口 " + candidate);
                return candidate;
            } catch (IOException error) {
                lastError = error;
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        throw lastError != null ? lastError : new IOException("no free port");
    }

    void stop() {
        isRunning = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        serverSocket = null;
        acceptThread = null;
        log("服务已停止");
    }

    private void acceptLoop() {
        while (isRunning) {
            Socket client;
            try {
                client = serverSocket != null ? serverSocket.accept() : null;
            } catch (IOException error) {
                if (isRunning) log("accept 失败：" + error.getMessage());
                client = null;
            }
            if (client == null) continue;
            final Socket socket = client;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    handle(socket);
                }
            }, "apk-upload-client");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(60_000);
            InputStream input = new BufferedInputStream(client.getInputStream());
            OutputStream output = client.getOutputStream();
            String requestLine = readLine(input);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeText(output, 400, "text/plain; charset=utf-8", "bad request line");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];
            Map<String, String> headers = readHeaders(input);

            if (headers.get("expect") != null
                    && headers.get("expect").toLowerCase(Locale.US).contains("100-continue")) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
            }

            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
            Map<String, String> params = parseQuery(query);
            if (!authorized(params)) {
                writeText(output, 403, "text/plain; charset=utf-8",
                        "令牌无效或已过期。请重新扫描车机屏幕上的二维码打开页面。");
                return;
            }
            if ("GET".equals(method) || "HEAD".equals(method)) {
                if ("/".equals(path) || "/index.html".equals(path)) {
                    writeText(output, 200, "text/html; charset=utf-8", pageHtml());
                } else if ("/status".equals(path)) {
                    writeText(output, 200, "application/json; charset=utf-8", statusJson());
                } else if ("/favicon.ico".equals(path)) {
                    writeText(output, 204, "text/plain", "");
                } else {
                    writeText(output, 404, "text/plain; charset=utf-8", "not found");
                }
            } else if ("PUT".equals(method) && "/upload".equals(path)) {
                handleUpload(input, output, headers, params);
            } else {
                writeText(output, 405, "text/plain; charset=utf-8", "method not allowed");
            }
        } catch (Throwable error) {
            log("请求处理失败：" + error.getClass().getSimpleName() + " " + error.getMessage());
        } finally {
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void handleUpload(InputStream input, OutputStream output, Map<String, String> headers,
                              Map<String, String> params) throws IOException {
        String rawName = params.get("name");
        if (rawName == null) rawName = headers.get("x-filename");
        String displayName = displayName(rawName);
        long length = -1;
        try {
            if (headers.get("content-length") != null) {
                length = Long.parseLong(headers.get("content-length").trim());
            }
        } catch (Exception ignored) {
        }
        if (length <= 0) {
            writeJson(output, 411, "{\"ok\":false,\"error\":\"缺少 Content-Length\"}");
            return;
        }
        if (length > MAX_BODY_BYTES) {
            writeJson(output, 413, "{\"ok\":false,\"error\":\"文件超过 " + (MAX_BODY_BYTES / 1048576) + " MB\"}");
            return;
        }
        if (!listener.canAcceptUpload() || !uploading.compareAndSet(false, true)) {
            writeJson(output, 409, "{\"ok\":false,\"error\":\"车机正在处理上一个 APK，请稍候再试\"}");
            return;
        }
        File dir = context.getFilesDir();
        File target = new File(dir, "upload.apk");
        File part = new File(dir, "upload.apk.part");
        boolean reported = false;
        try {
            if (target.exists()) target.delete();
            if (part.exists()) part.delete();
            MessageDigest digest = MessageDigest.getInstance("MD5");
            long copied = 0;
            long lastReport = 0;
            long start = System.currentTimeMillis();
            try (FileOutputStream fos = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                while (copied < length) {
                    int want = (int) Math.min(buffer.length, length - copied);
                    int read = input.read(buffer, 0, want);
                    if (read <= 0) break;
                    fos.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    copied += read;
                    long now = System.currentTimeMillis();
                    if (now - lastReport >= 150 || copied == length) {
                        lastReport = now;
                        listener.onUploadProgress(displayName, copied, length);
                    }
                }
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Exception ignored) {
                }
            }
            if (copied < length) {
                part.delete();
                String msg = "上传中断（收到 " + copied + " / " + length + " 字节）";
                writeJson(output, 400, "{\"ok\":false,\"error\":\"" + escape(msg) + "\"}");
                reported = true;
                listener.onUploadFailed(msg);
                return;
            }
            if (!part.renameTo(target)) {
                target.delete();
                if (!part.renameTo(target)) {
                    part.delete();
                    String msg = "无法保存上传文件";
                    writeJson(output, 500, "{\"ok\":false,\"error\":\"" + escape(msg) + "\"}");
                    reported = true;
                    listener.onUploadFailed(msg);
                    return;
                }
            }
            String md5 = hex(digest.digest());
            writeJson(output, 200, "{\"ok\":true,\"name\":\"" + escape(displayName)
                    + "\",\"size\":" + copied + ",\"md5\":\"" + md5 + "\"}");
            reported = true;
            listener.onUploadFinished(displayName, target, copied, md5, System.currentTimeMillis() - start);
        } catch (Throwable error) {
            if (part.exists()) part.delete();
            String msg = error.getClass().getSimpleName() + ": " + error.getMessage();
            try {
                writeJson(output, 500, "{\"ok\":false,\"error\":\"" + escape(msg) + "\"}");
            } catch (Exception ignored) {
            }
            reported = true;
            listener.onUploadFailed(msg);
        } finally {
            uploading.set(false);
            if (!reported) {
                // client went away mid-request; nothing more to tell
            }
        }
    }

    private String statusJson() {
        return "{\"ok\":true,\"state\":\"" + escape(listener.statusState())
                + "\",\"text\":\"" + escape(listener.statusText()) + "\"}";
    }

    // ------------------------------------------------------------------ helpers

    /** Keeps the phone-visible name (e.g. "微信.apk.1") for display only; never used as a path. */
    static String displayName(String raw) {
        if (raw == null) return "upload.apk";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 120; i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\\') continue;
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isEmpty() || cleaned.startsWith(".")) cleaned = "upload" + cleaned;
        return cleaned.isEmpty() ? "upload.apk" : cleaned;
    }

    private boolean authorized(Map<String, String> params) {
        String given = params.get("t");
        if (given == null) return false;
        if (given.length() != token.length()) return false;
        int diff = 0;
        for (int i = 0; i < token.length(); i++) {
            diff |= token.charAt(i) ^ given.charAt(i);
        }
        return diff == 0;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                out.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int current = input.read();
            if (current < 0) {
                return buffer.size() == 0 ? null : new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
            if (current == '\n') {
                String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
                return previous == '\r' ? text.substring(0, text.length() - 1) : text;
            }
            buffer.write(current);
            previous = current;
            if (buffer.size() > 16 * 1024) return null;
        }
    }

    private static Map<String, String> readHeaders(InputStream input) throws IOException {
        Map<String, String> headers = new HashMap<>();
        while (true) {
            String line = readLine(input);
            if (line == null || line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
            }
        }
        return headers;
    }

    private static void writeText(OutputStream output, int code, String contentType, String body)
            throws IOException {
        writeBinary(output, code, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBinary(OutputStream output, int code, String contentType, byte[] bytes)
            throws IOException {
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 204: reason = "No Content"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            case 409: reason = "Conflict"; break;
            case 411: reason = "Length Required"; break;
            case 413: reason = "Payload Too Large"; break;
            case 500: reason = "Internal Server Error"; break;
            default: reason = "Error"; break;
        }
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(bytes.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: close\r\n\r\n");
        output.write(head.toString().getBytes(StandardCharsets.UTF_8));
        output.write(bytes);
        output.flush();
    }

    private static void writeJson(OutputStream output, int code, String body) throws IOException {
        writeText(output, code, "application/json; charset=utf-8", body);
    }

    private static String escape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(' ');
                    else out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private void log(String message) {
        try {
            listener.onLog(message);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ addresses (from DiPlay)

    /** IPv4 addresses of the interfaces the phone can reach; Wi-Fi / AP first, p2p last. */
    static List<String> localIpv4(Context context) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        List<String> active = activeLanAddresses(context);
        found.addAll(active);
        try {
            List<NetworkInterface> list = Collections.list(NetworkInterface.getNetworkInterfaces());
            Collections.sort(list, new java.util.Comparator<NetworkInterface>() {
                @Override
                public int compare(NetworkInterface a, NetworkInterface b) {
                    return rank(a.getName()) - rank(b.getName());
                }
            });
            for (NetworkInterface network : list) {
                boolean loopback;
                boolean up;
                try {
                    loopback = network.isLoopback();
                    up = network.isUp();
                } catch (Exception e) {
                    continue;
                }
                if (loopback || !up) continue;
                String name = network.getName() == null ? "" : network.getName().toLowerCase(Locale.US);
                // Only Wi-Fi / hotspot AP / Ethernet / Wi-Fi Direct interfaces can be reached by the
                // phone's browser. Cellular interfaces (rmnet*, ccmni*, seth*, ...) must never be
                // advertised: after Wi-Fi drops they would produce a QR code nobody can open.
                if (rank(name) >= 3) continue;
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (!(address instanceof Inet4Address) || address.isLoopbackAddress()) continue;
                    String host = address.getHostAddress();
                    if (host == null || host.startsWith("169.254.")) continue;
                    found.add(host);
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(found);
    }

    private static List<String> activeLanAddresses(Context context) {
        List<String> out = new ArrayList<>();
        try {
            ConnectivityManager manager =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return out;
            Network network = manager.getActiveNetwork();
            if (network == null) return out;
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null) return out;
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return out;
            }
            LinkProperties props = manager.getLinkProperties(network);
            if (props == null || props.getLinkAddresses() == null) return out;
            for (LinkAddress link : props.getLinkAddresses()) {
                InetAddress address = link.getAddress();
                if (!(address instanceof Inet4Address) || address.isLoopbackAddress()) continue;
                String host = address.getHostAddress();
                if (host == null || host.startsWith("169.254.")) continue;
                out.add(host);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static int rank(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        if (lower.startsWith("wlan") || lower.startsWith("ap") || lower.startsWith("swlan")
                || lower.startsWith("softap") || lower.startsWith("wifi")) return 0;
        if (lower.startsWith("eth")) return 1;
        if (lower.startsWith("p2p")) return 2;
        return 3;
    }

    // ------------------------------------------------------------------ phone page

    private String pageHtml() {
        return PAGE.replace("%TOKEN%", token);
    }

    private static final String PAGE =
            "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>\n"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>\n"
            + "<title>APK 上传到车机</title><style>\n"
            + "body{font-family:-apple-system,'PingFang SC',sans-serif;margin:0;padding:22px;background:#101418;color:#e6edf3}\n"
            + "h1{font-size:23px;margin:0 0 8px}p{color:#9fb0c0;line-height:1.6;margin:8px 0;font-size:15px}\n"
            + ".card{background:#1a2027;border-radius:16px;padding:18px;margin:16px 0}\n"
            + "input[type=file]{width:100%;padding:14px;background:#0d1116;border:1px dashed #3c4a57;border-radius:12px;color:#e6edf3;font-size:15px;box-sizing:border-box}\n"
            + "button{width:100%;padding:16px;margin-top:14px;font-size:17px;border:0;border-radius:12px;background:#2f81f7;color:#fff;font-weight:600}\n"
            + "button:disabled{background:#3c4a57}\n"
            + ".bar{height:10px;background:#0d1116;border-radius:5px;margin-top:14px;overflow:hidden}\n"
            + ".bar>i{display:block;height:100%;width:0;background:#3fb950;transition:width .15s}\n"
            + "#out{white-space:pre-wrap;word-break:break-all;font-size:14px;margin-top:12px;color:#8b949e;line-height:1.5}\n"
            + ".ok{color:#3fb950!important}.err{color:#f85149!important}\n"
            + "#car{font-size:14px;color:#c9d1d9;line-height:1.6;white-space:pre-wrap;word-break:break-all}\n"
            + ".tag{display:inline-block;padding:2px 8px;border-radius:8px;background:#0d1116;color:#8b949e;font-size:12px;margin-right:6px}\n"
            + "code{word-break:break-all;color:#79c0ff}\n"
            + "</style></head><body><h1>APK 上传到车机</h1>\n"
            + "<p>在手机上选择要安装的 APK，点「上传到车机」。<b>任意文件名都可以</b>：微信 / QQ 保存的 <code>xxx.apk.1</code>、<code>xxx.apk.2</code> 等带后缀的文件也能直接选。</p>\n"
            + "<p>文件会传到车机的 <code>/data/local/tmp/temp.apk</code>，然后在车机上点「安装」。</p>\n"
            + "<div class='card'><input id='f' type='file'>\n"
            + "<div id='picked' style='font-size:13px;color:#8b949e;margin-top:8px'></div>\n"
            + "<button id='up'>上传到车机</button><div class='bar'><i id='p'></i></div><div id='out'></div></div>\n"
            + "<div class='card'><div class='tag'>车机状态</div><div id='car'>读取中…</div></div>\n"
            + "<script>\n"
            + "var TOKEN='%TOKEN%';\n"
            + "var fEl=document.getElementById('f'),upEl=document.getElementById('up'),outEl=document.getElementById('out'),barEl=document.getElementById('p'),carEl=document.getElementById('car'),pickedEl=document.getElementById('picked');\n"
            + "function mb(n){return (n/1048576).toFixed(1)+' MB';}\n"
            + "fEl.onchange=function(){var f=fEl.files[0];pickedEl.textContent=f?('已选择：'+f.name+'（'+mb(f.size)+'）'):'';outEl.textContent='';outEl.className='';};\n"
            + "function poll(){fetch('/status?t='+encodeURIComponent(TOKEN)).then(function(r){return r.json()}).then(function(d){if(d&&d.ok){carEl.textContent=d.text||'';}else{carEl.textContent='状态读取失败';}}).catch(function(){carEl.textContent='无法连接车机，请确认手机与车机在同一网络';});}\n"
            + "upEl.onclick=function(){var f=fEl.files[0];if(!f){outEl.className='err';outEl.textContent='请先选择 APK 文件';return;}\n"
            + "var btn=upEl;btn.disabled=true;barEl.style.width='0%';outEl.className='';var t0=Date.now();\n"
            + "outEl.textContent='上传中：'+f.name+'（'+mb(f.size)+'）';\n"
            + "var xhr=new XMLHttpRequest();\n"
            + "xhr.open('PUT','/upload?t='+encodeURIComponent(TOKEN)+'&name='+encodeURIComponent(f.name),true);\n"
            + "xhr.setRequestHeader('Content-Type','application/octet-stream');\n"
            + "xhr.upload.onprogress=function(e){if(e.lengthComputable){var pct=Math.round(e.loaded*100/e.total);barEl.style.width=pct+'%';\n"
            + "var sec=Math.max(0.2,(Date.now()-t0)/1000);outEl.textContent='上传中 '+pct+'%  '+mb(e.loaded)+' / '+mb(e.total)+'  ('+mb(e.loaded/sec)+'/s)';}};\n"
            + "xhr.onload=function(){btn.disabled=false;var d=null;try{d=JSON.parse(xhr.responseText)}catch(e){}\n"
            + "if(d&&d.ok){barEl.style.width='100%';outEl.className='ok';outEl.textContent='上传成功：'+d.name+'（'+mb(d.size)+'）\\nMD5 '+d.md5+'\\n车机正在写入 /data/local/tmp/temp.apk，请看电视屏幕日志；写好后在车机上点「安装」。';poll();return;}\n"
            + "outEl.className='err';outEl.textContent='上传失败：'+((d&&d.error)||('HTTP '+xhr.status));};\n"
            + "xhr.onerror=function(){btn.disabled=false;outEl.className='err';outEl.textContent='网络错误：请确认手机与车机在同一网络，且未切到其他 Wi-Fi';};\n"
            + "xhr.send(f);};\n"
            + "poll();setInterval(poll,1500);\n"
            + "</script></body></html>\n";
}
