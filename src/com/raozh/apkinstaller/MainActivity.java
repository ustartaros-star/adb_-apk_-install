package com.raozh.apkinstaller;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements UploadServer.Listener {
    private static final String TAG = "ApkInstaller";
    private static final String REMOTE_TMP = "/data/local/tmp/temp.apk";
    private static final String PREFS = "apkinstaller";
    private static final String KEY_PASSWORD = "password";
    private static final String DEFAULT_PASSWORD = "adb36987";
    private static final int MAX_LOG_CHARS = 120_000;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuffer = new StringBuilder();
    private final List<String> addresses = new ArrayList<>();

    private SharedPreferences prefs;
    private Drawable defaultIcon;

    private TextView adbStatusView;
    private TextView ipInfoView;
    private EditText passwordInput;
    private Button qrButton;
    private Button reconnectButton;
    private ImageView apkIconView;
    private TextView apkNameView;
    private TextView apkMetaView;
    private TextView uploadStateView;
    private Button installButton;
    private Button clearLogButton;
    private ScrollView rootScroll;
    private ScrollView logScroll;
    private TextView logView;
    /** True on short screens (e.g. a phone in landscape): the whole page scrolls as one column. */
    private boolean compactLayout;

    // QR dialog views (only while the dialog is showing)
    private Dialog qrDialog;
    private ImageView qrImageView;
    private TextView qrUrlView;
    private TextView qrAltView;
    private TextView qrStateView;
    private Button qrSwitchButton;
    private Button qrRestartButton;

    private volatile UploadServer server;
    private volatile boolean serverStarted;
    private volatile boolean serverStarting;
    private String token;
    private int addressIndex;
    private boolean addressInitLogged;
    private String lastQrUrl;

    // Shared state (written by worker/server threads, read by UI)
    private volatile boolean processing;
    private volatile boolean hasUpload;
    private volatile boolean pushed;
    private volatile String statusState = "idle";
    private volatile String statusText = "等待手机上传 APK";
    private volatile String currentName;
    private volatile long currentSize;
    private volatile String currentMd5;
    private volatile ApkMeta currentMeta;
    private volatile File currentFile;
    private volatile String lastResult;

    private ConnectivityManager.NetworkCallback networkCallback;

    private static final class ApkMeta {
        final String packageName;
        final String versionName;
        final long versionCode;
        final String label;
        final Drawable icon;

        ApkMeta(String packageName, String versionName, long versionCode, String label, Drawable icon) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.label = label;
            this.icon = icon;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        defaultIcon = getResources().getDrawable(R.mipmap.ic_launcher, getTheme());

        adbStatusView = findViewById(R.id.adb_status);
        ipInfoView = findViewById(R.id.ip_info);
        passwordInput = findViewById(R.id.password);
        qrButton = findViewById(R.id.btn_qr);
        reconnectButton = findViewById(R.id.btn_reconnect);
        apkIconView = findViewById(R.id.apk_icon);
        apkNameView = findViewById(R.id.apk_name);
        apkMetaView = findViewById(R.id.apk_meta);
        uploadStateView = findViewById(R.id.upload_state);
        installButton = findViewById(R.id.btn_install);
        clearLogButton = findViewById(R.id.btn_clear_log);
        rootScroll = findViewById(R.id.root_scroll);
        logScroll = findViewById(R.id.log_scroll);
        logView = findViewById(R.id.log_text);

        // Short screens (phones, especially in landscape) have only ~360dp of height; the fixed
        // header + card would leave the log console a few dp tall. There the log console grows to
        // its full content height and the whole page (root_scroll) scrolls instead. Car head units
        // (>= 480dp tall) keep the original layout: log console fills the rest and scrolls inside.
        compactLayout = getResources().getDisplayMetrics().heightPixels < dp(480);
        if (compactLayout) {
            ViewGroup.LayoutParams lp = logScroll.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                llp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                llp.weight = 0f;
                logScroll.setLayoutParams(llp);
            }
            logScroll.setMinimumHeight(dp(160));
            logScroll.setNestedScrollingEnabled(false);
        }

        passwordInput.setText(prefs.getString(KEY_PASSWORD, DEFAULT_PASSWORD));
        passwordInput.setSelection(passwordInput.getText().length());

        token = UploadServer.newToken();

        qrButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showQrDialog();
            }
        });
        reconnectButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                savePassword();
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        ensureAdb(true);
                    }
                });
            }
        });
        installButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startInstall();
            }
        });
        clearLogButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                logBuffer.setLength(0);
                logView.setText("");
            }
        });

        updateUiApkCard();
        log("APK 安装助手已启动");
        log("流程: 手机扫码 → 网页选 APK 上传 → 写入 " + REMOTE_TMP + "（校验 MD5）→ 点「安装」执行 pm install -r -d → 校验安装结果 → 删除临时文件");

        registerNetworkWatch();

        executor.execute(new Runnable() {
            @Override
            public void run() {
                startServer();
                ensureAdb(true);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAddresses();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            if (networkCallback != null) {
                ConnectivityManager manager =
                        (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (manager != null) manager.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {
        }
        try {
            if (qrDialog != null) qrDialog.dismiss();
        } catch (Exception ignored) {
        }
        if (server != null) server.stop();
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ helpers

    private String pwd() {
        String p = passwordInput.getText().toString().trim();
        return p.isEmpty() ? DEFAULT_PASSWORD : p;
    }

    private void savePassword() {
        prefs.edit().putString(KEY_PASSWORD, pwd()).apply();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private static String fmtSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static String oneLine(String s) {
        if (s == null) return "(null)";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.isEmpty() ? "(无输出)" : t;
    }

    /** Appends to the scrollable console (called on the UI thread only). */
    private void appendLog(String message) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        for (String line : message.split("\n", -1)) {
            logBuffer.append(ts).append("  ").append(line).append('\n');
        }
        if (logBuffer.length() > MAX_LOG_CHARS) {
            int cut = logBuffer.length() - MAX_LOG_CHARS;
            int nl = logBuffer.indexOf("\n", cut);
            logBuffer.delete(0, nl >= 0 ? nl + 1 : cut);
        }
        logView.setText(logBuffer.toString());
        if (compactLayout) {
            // Keep following new lines only when the user is already at the bottom of the page, so
            // scrolling up to read earlier logs is not fought by incoming lines.
            final boolean stick = rootScroll.getChildCount() == 0
                    || rootScroll.getScrollY() + rootScroll.getHeight()
                    >= rootScroll.getChildAt(0).getHeight() - dp(48);
            if (stick) {
                rootScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        rootScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        } else {
            logScroll.post(new Runnable() {
                @Override
                public void run() {
                    logScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private void log(final String message) {
        Log.i(TAG, message);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                appendLog(message);
            }
        });
    }

    private void setAdbState(final String text) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                adbStatusView.setText(text);
            }
        });
    }

    /** Car-side state shown on the QR dialog and polled by the phone page. */
    private void setStatus(String state, String text) {
        statusState = state;
        statusText = text;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                refreshQrStateUi();
            }
        });
    }

    // ------------------------------------------------------------------ UploadServer.Listener

    @Override
    public void onLog(String message) {
        log("服务: " + message);
    }

    @Override
    public void onUploadProgress(String name, long received, long total) {
        int pct = total > 0 ? (int) (received * 100 / total) : 0;
        statusState = "uploading";
        statusText = "正在接收 " + name + "：" + pct + "%（" + fmtSize(received) + " / " + fmtSize(total) + "）";
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                refreshQrStateUi();
            }
        });
    }

    @Override
    public void onUploadFinished(final String originalName, final File file, final long size,
                                 final String md5, final long costMs) {
        processing = true;
        statusState = "received";
        statusText = "已接收 " + originalName + "（" + fmtSize(size) + "，用时 " + costMs + " ms），正在写入车机 " + REMOTE_TMP + " …";
        log("上传完成: " + originalName + " | " + size + " 字节 | 用时 " + costMs + " ms | MD5 " + md5);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                refreshQrStateUi();
            }
        });
        executor.execute(new Runnable() {
            @Override
            public void run() {
                handleUploaded(originalName, file, size, md5);
            }
        });
    }

    @Override
    public void onUploadFailed(String reason) {
        log("上传失败: " + reason);
        setStatus("failed", "上传失败：" + reason);
    }

    @Override
    public boolean canAcceptUpload() {
        return !processing;
    }

    @Override
    public String statusState() {
        return statusState;
    }

    @Override
    public String statusText() {
        return statusText;
    }

    // ------------------------------------------------------------------ server + addresses + QR

    private void startServer() {
        if (serverStarted && server != null && server.isRunning()) return;
        try {
            server = new UploadServer(this, token, this);
            int port = server.start();
            serverStarted = true;
            log("HTTP 上传服务已启动: 端口 " + port + "（绑定 0.0.0.0，换网络无需重新绑定，只需更新二维码地址）");
        } catch (Throwable t) {
            server = null;
            serverStarted = false;
            log("错误: 上传服务启动失败: " + t);
        }
        refreshAddresses();
    }

    /** Starts the server if it is not running yet (e.g. it failed while the network was down). */
    private void scheduleStartServerIfNeeded() {
        if (serverStarting || serverStarted) return;
        serverStarting = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!serverStarted) startServer();
                } finally {
                    serverStarting = false;
                }
            }
        });
    }

    /** Stops and re-binds the HTTP server (button in the QR dialog); keeps the port if it is free. */
    private void restartServer() {
        log("== 重启上传服务 ==");
        try {
            if (server != null) server.stop();
        } catch (Throwable ignored) {
        }
        serverStarted = false;
        server = null;
        startServer();
        log(serverStarted
                ? "重启完成: 端口 " + (server != null ? server.port() : -1) + " 已重新监听 0.0.0.0"
                : "重启失败: 上传服务未能启动");
    }

    private void registerNetworkWatch() {
        try {
            ConnectivityManager manager =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    refreshAddresses();
                }

                @Override
                public void onLost(Network network) {
                    refreshAddresses();
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    refreshAddresses();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    refreshAddresses();
                }
            };
            manager.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception ignored) {
        }
    }

    private static String joinAddresses(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String item : list) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(item);
        }
        return sb.length() == 0 ? "(无)" : sb.toString();
    }

    /** Recomputes the car's reachable IPv4 addresses and refreshes the header / QR dialog. */
    private void refreshAddresses() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                List<String> old = new ArrayList<>(addresses);
                addresses.clear();
                addresses.addAll(UploadServer.localIpv4(MainActivity.this));
                if (addressIndex >= addresses.size()) addressIndex = 0;
                boolean changed = !old.equals(addresses);
                if (changed && addressInitLogged) {
                    log("网络地址变化: " + joinAddresses(old) + " -> " + joinAddresses(addresses)
                            + "（二维码/地址已自动刷新）");
                }
                addressInitLogged = true;
                boolean running = server != null && serverStarted;
                if (!running) {
                    ipInfoView.setText(addresses.isEmpty() ? "未检测到 Wi-Fi/热点 IP" : "上传服务启动中…");
                    if (!addresses.isEmpty()) scheduleStartServerIfNeeded();
                } else if (addresses.isEmpty()) {
                    ipInfoView.setText("未检测到 Wi-Fi/热点 IP");
                } else {
                    ipInfoView.setText("http://" + addresses.get(addressIndex) + ":" + server.port() + "/");
                }
                refreshQrViews();
            }
        });
    }

    private String urlFor(int index) {
        UploadServer current = server;
        if (current == null || !serverStarted || index < 0 || index >= addresses.size()) return null;
        return "http://" + addresses.get(index) + ":" + current.port() + "/?t=" + token;
    }

    private void showQrDialog() {
        if (server == null || !serverStarted) {
            log("上传服务尚未就绪，正在尝试启动…");
            scheduleStartServerIfNeeded();
            refreshAddresses();
            return;
        }
        refreshAddresses();
        View view = getLayoutInflater().inflate(R.layout.dialog_qr, null);
        qrImageView = view.findViewById(R.id.qr_image);
        qrUrlView = view.findViewById(R.id.qr_url);
        qrAltView = view.findViewById(R.id.qr_alt);
        qrStateView = view.findViewById(R.id.qr_state);
        qrSwitchButton = view.findViewById(R.id.btn_qr_switch);
        qrRestartButton = view.findViewById(R.id.btn_qr_restart);
        Button close = view.findViewById(R.id.btn_qr_close);

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(view);
        dialog.setCanceledOnTouchOutside(true);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        View.OnClickListener switchAddress = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (addresses.size() > 1) {
                    addressIndex = (addressIndex + 1) % addresses.size();
                    log("手动切换地址: " + addresses.get(addressIndex) + "（第 " + (addressIndex + 1) + "/" + addresses.size() + " 个）");
                    refreshAddresses();
                }
            }
        };
        qrImageView.setOnClickListener(switchAddress);
        qrUrlView.setOnClickListener(switchAddress);
        qrSwitchButton.setOnClickListener(switchAddress);
        qrRestartButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        restartServer();
                    }
                });
            }
        });
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                qrDialog = null;
                qrImageView = null;
                qrUrlView = null;
                qrAltView = null;
                qrStateView = null;
                qrSwitchButton = null;
                qrRestartButton = null;
                lastQrUrl = null;
            }
        });
        qrDialog = dialog;
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            int width = Math.min(screenW - dp(48), dp(360));
            // On short screens (e.g. a phone held in landscape) hide the hint, tighten padding and
            // shrink the QR image so URL, state and all three buttons stay visible without
            // scrolling. Car head units keep the full 240dp QR and the hint.
            boolean compact = screenH < dp(480);
            TextView hint = view.findViewById(R.id.qr_hint);
            if (compact) hint.setVisibility(View.GONE);
            int padH = dp(compact ? 14 : 18);
            int padV = dp(compact ? 10 : 18);
            view.setPadding(padH, padV, padH, padV);
            int availH = screenH - dp(84);
            int fixedH = dp(compact ? 168 : 212);
            int qrSize = Math.min(dp(240), Math.max(dp(88), availH - fixedH));
            ViewGroup.LayoutParams qrLp = qrImageView.getLayoutParams();
            qrLp.width = qrSize;
            qrLp.height = qrSize;
            qrImageView.setLayoutParams(qrLp);
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        refreshQrViews();
        String currentUrl = urlFor(addressIndex);
        log(currentUrl != null
                ? "二维码页面已打开: " + currentUrl
                : "二维码页面已打开，但未检测到可用的 Wi-Fi / 热点地址（等待网络恢复后自动刷新）");
    }

    private void refreshQrStateUi() {
        if (qrDialog != null && qrDialog.isShowing() && qrStateView != null) {
            qrStateView.setText(statusText);
        }
    }

    /** Fills QR image / URL / state in the open dialog (UI thread). */
    private void refreshQrViews() {
        if (qrDialog == null || !qrDialog.isShowing() || qrImageView == null) return;
        UploadServer current = server;
        String primary = urlFor(addressIndex);
        if (primary == null || current == null) {
            qrImageView.setImageDrawable(null);
            qrImageView.setTag(null);
            qrUrlView.setText("未检测到可用的 Wi-Fi / 热点地址");
            qrAltView.setText("请先让车机连接手机热点或 Wi-Fi，联网后会自动刷新");
            if (qrSwitchButton != null) qrSwitchButton.setVisibility(View.GONE);
            return;
        }
        if (!primary.equals(qrImageView.getTag())) {
            Bitmap bitmap = QrUtil.encode(primary, 640);
            qrImageView.setImageBitmap(bitmap);
            qrImageView.setTag(primary);
            if (lastQrUrl != null && !lastQrUrl.equals(primary)) {
                log("二维码已刷新: " + lastQrUrl + " -> " + primary);
            }
            lastQrUrl = primary;
        }
        qrUrlView.setText(primary);
        if (addresses.size() > 1) {
            StringBuilder others = new StringBuilder();
            for (int i = 0; i < addresses.size(); i++) {
                if (i == addressIndex) continue;
                if (others.length() > 0) others.append("   ");
                others.append("http://").append(addresses.get(i)).append(":").append(current.port()).append("/");
            }
            qrAltView.setText("其他地址: " + others + "\n点二维码 / 地址 / 「切换地址」可切换（共 " + addresses.size() + " 个）");
            if (qrSwitchButton != null) {
                qrSwitchButton.setVisibility(View.VISIBLE);
                qrSwitchButton.setText("切换地址 (" + (addressIndex + 1) + "/" + addresses.size() + ")");
            }
        } else {
            qrAltView.setText("");
            if (qrSwitchButton != null) qrSwitchButton.setVisibility(View.GONE);
        }
        qrStateView.setText(statusText);
    }

    // ------------------------------------------------------------------ ADB

    private boolean adbAccessible() {
        if (!ShellRunner.portOpen(400)) return false;
        LocalAdb adb = new LocalAdb(AdbKeys.load(this));
        try {
            return adb.connect(false) == LocalAdb.Access.READY;
        } catch (Throwable t) {
            return false;
        } finally {
            adb.close();
        }
    }

    /**
     * Ensures adbd listens on 5555 (AdbWifiBootstrap: settings/setprop via su then sh) and that
     * our ADB key is accepted. With mayAsk the car may show its "Allow USB debugging?" dialog.
     */
    private boolean ensureAdb(boolean mayAsk) {
        log("== 检查无线 ADB (127.0.0.1:5555) ==");
        if (!ShellRunner.portOpen(400)) {
            log("端口 5555 未监听，尝试开启无线 ADB: settings put global adb_enabled 1; setprop service.adb.tcp.port 5555; setprop ctl.restart adbd");
            String detail = ShellRunner.bootstrap(pwd(), 4000);
            log("开启输出:\n" + detail);
            if (!ShellRunner.portOpen(600)) {
                log("开启失败: 端口 5555 仍未监听（车机可能未 root，或 su 未允许本应用）");
                setAdbState("ADB: 开启失败");
                return false;
            }
            log("端口 5555 已开始监听");
        } else {
            log("端口 5555 已在监听");
        }
        LocalAdb adb = new LocalAdb(AdbKeys.load(this));
        try {
            if (mayAsk) {
                log("连接 127.0.0.1:5555… 如车机弹出「允许 USB 调试吗？」，请勾选「始终允许」并点「确定」（最多等 60 秒）");
            }
            LocalAdb.Access access = adb.connect(mayAsk);
            log("ADB 握手结果: " + access);
            if (access == LocalAdb.Access.READY) {
                String id = adb.shellWithPassword("id", pwd(), 8_000);
                log("adb shell id => " + oneLine(id));
                setAdbState("ADB: 已连接");
                return true;
            }
            if (access == LocalAdb.Access.NOT_APPROVED) {
                log("ADB 未授权：请在车机上允许 USB 调试（勾选「始终允许」），再点「重连ADB」");
                setAdbState("ADB: 等待授权");
            } else if (access == LocalAdb.Access.UNSUPPORTED) {
                log("ADB 使用 TLS（Android 11+ 无线调试），本工具不支持");
                setAdbState("ADB: 不支持");
            } else {
                log("ADB 不可达");
                setAdbState("ADB: 不可达");
            }
            return false;
        } catch (Throwable t) {
            log("ADB 连接异常: " + t);
            setAdbState("ADB: 异常");
            return false;
        } finally {
            adb.close();
        }
    }

    /** Runs one command through a fresh local ADB connection; null when the link or shell failed. */
    private String adbCmd(String command, int timeoutMs) {
        LocalAdb adb = new LocalAdb(AdbKeys.load(this));
        try {
            LocalAdb.Access access = adb.connect(false);
            if (access != LocalAdb.Access.READY) {
                log("ADB 未就绪: " + access + (access == LocalAdb.Access.NOT_APPROVED
                        ? "（需在车机上允许调试授权，请点「重连ADB」）" : ""));
                if (access == LocalAdb.Access.NOT_APPROVED) setAdbState("ADB: 等待授权");
                return null;
            }
            return adb.shellWithPassword(command, pwd(), timeoutMs);
        } catch (Throwable t) {
            log("ADB 命令异常: " + t);
            return null;
        } finally {
            adb.close();
        }
    }

    // ------------------------------------------------------------------ upload handling

    private void handleUploaded(String name, File file, long size, String md5) {
        try {
            log("--> 处理上传文件: " + name + " (" + fmtSize(size) + ")");
            if (!looksLikeZip(file)) {
                log("提示: 文件头不是 PK（不是标准 ZIP/APK），仍会尝试安装");
            }
            ApkMeta meta = parseApk(file);
            if (meta != null) {
                log("APK 信息: " + meta.label + " | 包名 " + meta.packageName
                        + " | versionName " + meta.versionName + " | versionCode " + meta.versionCode);
            } else {
                log("提示: 无法解析 APK 包信息（可能不是有效 APK，或为 split APK）；安装时仅以 pm 输出为准");
            }
            currentName = name;
            currentSize = size;
            currentMd5 = md5;
            currentMeta = meta;
            currentFile = file;
            hasUpload = false;
            pushed = false;
            lastResult = null;
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    updateUiApkCard();
                }
            });

            if (!adbAccessible()) {
                log("ADB 尚未就绪，尝试重新连接…");
                ensureAdb(false);
            }
            boolean ok = pushToTmp(file, size, md5);
            if (ok) {
                pushed = true;
                hasUpload = true;
                setStatus("ready", "已写入 " + REMOTE_TMP + " 并校验一致（" + name + "，" + fmtSize(size) + "），请在车机上点「安装」");
            } else {
                setStatus("failed", "写入 " + REMOTE_TMP + " 失败（" + name + "），请查看车机日志；可点「重连ADB」后重新上传");
            }
        } catch (Throwable t) {
            log("处理上传文件出错: " + t);
            setStatus("failed", "处理上传文件出错: " + t);
        } finally {
            processing = false;
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    updateUiApkCard();
                    refreshQrStateUi();
                }
            });
        }
    }

    private static boolean looksLikeZip(File file) {
        try (InputStream in = new FileInputStream(file)) {
            int a = in.read();
            int b = in.read();
            return a == 'P' && b == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private ApkMeta parseApk(File file) {
        try {
            PackageManager pm = getPackageManager();
            PackageInfo info = pm.getPackageArchiveInfo(file.getAbsolutePath(), 0);
            if (info == null || info.applicationInfo == null) return null;
            ApplicationInfo app = info.applicationInfo;
            app.sourceDir = file.getAbsolutePath();
            app.publicSourceDir = file.getAbsolutePath();
            String label = info.packageName;
            try {
                CharSequence cs = app.loadLabel(pm);
                if (cs != null && cs.length() > 0) label = cs.toString();
            } catch (Throwable ignored) {
            }
            Drawable icon = null;
            try {
                icon = app.loadIcon(pm);
            } catch (Throwable ignored) {
            }
            return new ApkMeta(info.packageName,
                    info.versionName == null ? "-" : info.versionName,
                    info.getLongVersionCode(), label, icon);
        } catch (Throwable t) {
            log("解析 APK 异常: " + t);
            return null;
        }
    }

    /**
     * Writes the uploaded file to /data/local/tmp/temp.apk. Primary path: adbd's binary-safe
     * "sync:" service (what `adb push` uses; unaffected by the shell password prompt). Fallbacks:
     * copy into the app's external dir + shell cp, then su cp. Every path is verified by md5+size.
     */
    private boolean pushToTmp(File file, long size, String md5) {
        log("--> 写入 " + REMOTE_TMP + "（" + fmtSize(size) + "）");
        boolean ok = false;
        LocalAdb adb = new LocalAdb(AdbKeys.load(this));
        try {
            LocalAdb.Access access = adb.connect(false);
            if (access == LocalAdb.Access.READY) {
                log("方式1: adb sync 服务直推（shell 用户，不经过密码交互终端）…");
                LocalAdb.PushResult result = adb.push(REMOTE_TMP, file, new LocalAdb.ProgressListener() {
                    private int lastBucket = -1;
                    private long lastLog = 0;

                    @Override
                    public void onProgress(final long sent, final long total) {
                        final int pct = total > 0 ? (int) (sent * 100 / total) : 0;
                        statusState = "pushing";
                        statusText = "正在写入车机 " + REMOTE_TMP + "：" + pct + "%（" + fmtSize(sent) + " / " + fmtSize(total) + "）";
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                refreshQrStateUi();
                            }
                        });
                        long now = System.currentTimeMillis();
                        int bucket = pct / 25;
                        if (bucket != lastBucket || now - lastLog >= 1500 || sent >= total) {
                            lastBucket = bucket;
                            lastLog = now;
                            log("推送进度: " + pct + "% (" + sent + " / " + total + " 字节)");
                        }
                    }
                });
                log("adb push 返回: " + result.message);
                if (result.ok) ok = verifyRemote(md5, size);
            } else {
                log("ADB 未就绪 (" + access + ")，跳过 sync 直推");
            }
        } catch (Throwable t) {
            log("sync 直推异常: " + t);
        } finally {
            adb.close();
        }
        if (!ok) {
            log("方式2: 复制到应用外部目录后 shell cp …");
            ok = pushViaExternalCopy(file, md5, size);
        }
        if (!ok) {
            log("方式3: su cp …");
            ok = pushViaRootCopy(file, md5, size);
        }
        if (ok) {
            log("已写入 " + REMOTE_TMP + "（大小 " + size + " 字节，MD5 与本地一致）");
        } else {
            log("错误: 写入 " + REMOTE_TMP + " 失败");
        }
        return ok;
    }

    /** Reads remote md5 + size from adb shell output and compares with the local upload. */
    private boolean verifyRemote(String md5, long size) {
        String out = adbCmd("md5sum " + REMOTE_TMP + "; stat -c %s " + REMOTE_TMP, 10_000);
        if (out == null) {
            log("远端校验失败: adb 命令无返回");
            return false;
        }
        return remoteMatches(out, md5, size);
    }

    private boolean remoteMatches(String out, String md5, long size) {
        String remoteMd5 = null;
        long remoteSize = -1;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.matches("(?i)[0-9a-f]{32}.*")) {
                if (remoteMd5 == null) remoteMd5 = t.substring(0, 32).toLowerCase(Locale.US);
            } else if (t.matches("\\d+")) {
                remoteSize = Long.parseLong(t);
            }
        }
        boolean ok = md5 != null && md5.equalsIgnoreCase(remoteMd5) && remoteSize == size;
        log("远端校验: md5=" + remoteMd5 + " size=" + remoteSize
                + " | 本地 md5=" + md5 + " size=" + size + " => " + (ok ? "一致 ✓" : "不一致 ✗"));
        return ok;
    }

    private boolean pushViaExternalCopy(File file, String md5, long size) {
        File copy = null;
        try {
            File extDir = getExternalFilesDir(null);
            if (extDir == null) {
                log("外部目录不可用，跳过");
                return false;
            }
            if (!extDir.isDirectory() && !extDir.mkdirs()) {
                log("无法创建外部目录 " + extDir);
                return false;
            }
            copy = new File(extDir, "upload.apk");
            copyFile(file, copy);
            String path = copy.getAbsolutePath();
            log("已复制到 " + path + "，执行 shell cp …");
            String out = adbCmd("cp '" + path + "' " + REMOTE_TMP + " && chmod 644 " + REMOTE_TMP + " && echo CP_OK", 20_000);
            log("cp 返回: " + oneLine(out));
            return out != null && out.contains("CP_OK") && verifyRemote(md5, size);
        } catch (Throwable t) {
            log("外部复制回退失败: " + t);
            return false;
        } finally {
            if (copy != null && copy.exists()) copy.delete();
        }
    }

    private boolean pushViaRootCopy(File file, String md5, long size) {
        try {
            String out = ShellRunner.runWithRoot(
                    "cp '" + file.getAbsolutePath() + "' " + REMOTE_TMP + " && chmod 644 " + REMOTE_TMP + " && echo ROOT_CP_OK",
                    pwd());
            log("su cp 返回: " + oneLine(out));
            return out != null && out.contains("ROOT_CP_OK") && verifyRemote(md5, size);
        } catch (Throwable t) {
            log("su cp 回退失败: " + t);
            return false;
        }
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    // ------------------------------------------------------------------ install flow

    private void startInstall() {
        if (processing) {
            log("正在处理中，请稍候…");
            return;
        }
        final File file = currentFile;
        if (file == null || !file.exists() || currentName == null) {
            log("没有可安装的 APK：请先用手机扫码上传");
            return;
        }
        savePassword();
        processing = true;
        installButton.setEnabled(false);
        setStatus("installing", "正在安装 " + currentName + " …");
        executor.execute(new Runnable() {
            @Override
            public void run() {
                installFlow();
            }
        });
    }

    private void installFlow() {
        String name = currentName;
        try {
            log("== 开始安装: " + name + " ==");
            if (!adbAccessible()) {
                log("ADB 不可用，尝试重新连接…");
                ensureAdb(false);
            }
            // 预检 + (已写入时) 复核远端 md5/大小：合并成一条 shell 命令，少一次交互 shell 往返
            String preCmd = pushed
                    ? "id; md5sum " + REMOTE_TMP + "; stat -c %s " + REMOTE_TMP
                    : "id";
            String pre = adbCmd(preCmd, 12_000);
            if (pre == null || !pre.contains("uid=")) {
                log("安装中止: ADB shell 不可用，请点「重连ADB」后重试（文件仍在车机上，无需重新上传）");
                setStatus("failed", "安装失败：ADB 不可用，请点「重连ADB」后重试安装");
                return;
            }
            if (!pushed) {
                log("adb shell id => " + oneLine(pre));
            }
            boolean needPush = !pushed;
            if (pushed && !remoteMatches(pre, currentMd5, currentSize)) {
                log("远端临时文件校验不一致，重新写入…");
                needPush = true;
                pushed = false;
                hasUpload = false;
            }
            if (needPush) {
                log("将文件写入 " + REMOTE_TMP + " …");
                if (!pushToTmp(currentFile, currentSize, currentMd5)) {
                    log("安装中止: 无法写入 " + REMOTE_TMP);
                    setStatus("failed", "安装失败：无法写入 " + REMOTE_TMP + "，请查看日志");
                    return;
                }
                pushed = true;
                hasUpload = true;
            }

            String installCmd = "pm install -r -d " + REMOTE_TMP;
            log("执行: " + installCmd + "（最长等待 150 秒）");
            long started = System.currentTimeMillis();
            String out = adbCmd(installCmd, 150_000);
            long cost = System.currentTimeMillis() - started;
            if (out == null) {
                log("pm install 无返回（ADB 连接中断或超时）");
                cleanupRemoteTmp();
                cleanupLocalUpload();
                lastResult = "安装失败 ✗ " + name + "\npm install 未返回结果（ADB 中断/超时）";
                setStatus("failed", "安装失败：pm install 未返回结果（ADB 中断/超时），已清理临时文件");
                return;
            }
            log("adb 返回（" + cost + " ms）:\n" + (out.isEmpty() ? "(无输出)" : out));
            boolean pmSuccess = out.contains("Success");

            // 校验安装结果 + 删除 /data/local/tmp/temp.apk：合并成一条 shell 命令
            ApkMeta meta = currentMeta;
            String pkg = meta != null ? meta.packageName : null;
            StringBuilder postCmd = new StringBuilder();
            if (pkg != null) {
                postCmd.append("pm path ").append(pkg).append("; ");
                postCmd.append("dumpsys package ").append(pkg).append(" | grep -E 'versionCode=|versionName='; ");
            }
            postCmd.append("rm -f ").append(REMOTE_TMP)
                    .append("; if [ -e ").append(REMOTE_TMP).append(" ]; then echo STILL_EXISTS; else echo DELETED; fi");
            log("校验安装结果并删除 " + REMOTE_TMP + " …");
            String post = adbCmd(postCmd.toString(), 15_000);
            log("校验/清理返回:\n" + (post == null ? "(null)" : post.isEmpty() ? "(无输出)" : post));

            boolean pathOk = false;
            boolean dumpOk = false;
            boolean deleted = false;
            if (post != null) {
                for (String line : post.split("\n")) {
                    String t = line.trim();
                    if (t.startsWith("package:")) pathOk = true;
                    if (meta != null && t.contains("versionCode=" + meta.versionCode)) dumpOk = true;
                    if ("DELETED".equals(t)) deleted = true;
                    if ("STILL_EXISTS".equals(t)) deleted = false;
                }
            }
            boolean localOk = false;
            if (pkg != null) {
                try {
                    PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
                    localOk = pi != null && pi.getLongVersionCode() == meta.versionCode;
                    log("PackageManager 校验: 当前已安装 "
                            + (pi != null ? ("versionName=" + pi.versionName + " versionCode=" + pi.getLongVersionCode()) : "无记录")
                            + "，期望 versionName=" + meta.versionName + " versionCode=" + meta.versionCode
                            + " => " + (localOk ? "一致 ✓" : "不一致 ✗"));
                } catch (Throwable t) {
                    log("PackageManager 校验: 未查询到 " + pkg + "（" + t.getClass().getSimpleName() + "）");
                }
            }
            boolean verified;
            String note;
            if (pkg != null) {
                boolean versionOk = localOk || dumpOk;
                verified = pathOk && versionOk;
                note = "包名 " + pkg + "，versionName " + meta.versionName + "，versionCode " + meta.versionCode;
                log("校验明细: pm path=" + (pathOk ? "✓" : "✗")
                        + " | 版本一致=" + (versionOk ? "✓" : "✗")
                        + "（PackageManager " + (localOk ? "✓" : "✗") + " / dumpsys " + (dumpOk ? "✓" : "✗")
                        + "）| 临时文件删除=" + (deleted ? "✓" : "✗"));
            } else {
                verified = pmSuccess;
                note = "无法解析包信息，仅以 pm install 输出为准";
                log("清理 " + REMOTE_TMP + " => " + (deleted ? "DELETED ✓ 已删除" : "未确认删除 ✗"));
            }
            boolean installed = pmSuccess && verified;
            log("安装校验: pm输出=" + (pmSuccess ? "Success" : "非 Success") + " | 安装结果校验=" + (verified ? "通过 ✓" : "未通过 ✗"));

            cleanupLocalUpload();
            if (installed) {
                lastResult = "安装成功 ✓ " + name + "\n" + note;
                log("== 安装成功 ✓ " + name + "（" + note + "）==");
                setStatus("installed", "安装成功 ✓ " + name + "\n" + note + "\n已删除 " + REMOTE_TMP);
            } else {
                String reason = !pmSuccess
                        ? "pm install 返回失败: " + oneLine(out)
                        : "pm 输出 Success 但安装结果校验未通过";
                String shortReason = reason.length() > 120 ? reason.substring(0, 120) + "…（完整返回见日志）" : reason;
                lastResult = "安装失败 ✗ " + name + "：" + shortReason;
                log("== 安装失败 ✗ " + name + "：" + shortReason + " ==");
                setStatus("failed", "安装失败 ✗ " + shortReason + "\n已删除 " + REMOTE_TMP);
            }
        } catch (Throwable t) {
            log("安装流程异常: " + t);
            try {
                cleanupRemoteTmp();
            } catch (Throwable ignored) {
            }
            cleanupLocalUpload();
            lastResult = "安装异常 ✗ " + t;
            setStatus("failed", "安装流程异常: " + t);
        } finally {
            processing = false;
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    updateUiApkCard();
                    refreshQrStateUi();
                }
            });
        }
    }

    /** rm -f /data/local/tmp/temp.apk and verify it is really gone. */
    private void cleanupRemoteTmp() {
        String cmd = "rm -f " + REMOTE_TMP + "; if [ -e " + REMOTE_TMP + " ]; then echo STILL_EXISTS; else echo DELETED; fi";
        String out = adbCmd(cmd, 10_000);
        boolean deleted = out != null && out.contains("DELETED") && !out.contains("STILL_EXISTS");
        log("清理 " + REMOTE_TMP + " => " + oneLine(out) + (deleted ? " ✓ 已删除" : " ✗ 删除未确认"));
    }

    private void cleanupLocalUpload() {
        File f = currentFile;
        if (f != null && f.exists()) f.delete();
        currentFile = null;
        currentName = null;
        currentSize = 0;
        currentMd5 = null;
        currentMeta = null;
        hasUpload = false;
        pushed = false;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                updateUiApkCard();
            }
        });
    }

    // ------------------------------------------------------------------ APK card UI

    private void updateUiApkCard() {
        File file = currentFile;
        String name = currentName;
        if (file != null && file.exists() && name != null) {
            apkNameView.setText(name);
            StringBuilder meta = new StringBuilder();
            meta.append(fmtSize(currentSize)).append(" · 临时文件 ").append(REMOTE_TMP);
            ApkMeta m = currentMeta;
            if (m != null) {
                meta.append("\n").append(m.label).append(" · ").append(m.packageName);
                meta.append("\nversionName ").append(m.versionName).append(" · versionCode ").append(m.versionCode);
                apkIconView.setImageDrawable(m.icon != null ? m.icon : defaultIcon);
            } else {
                meta.append("\n无法解析 APK 包信息（安装时以 pm 输出为准）");
                apkIconView.setImageDrawable(defaultIcon);
            }
            apkMetaView.setText(meta.toString());
            uploadStateView.setText(hasUpload
                    ? "已校验就绪，点「安装」执行 pm install -r -d"
                    : "已上传到车机，但未确认写入 " + REMOTE_TMP + "；点「安装」会先重试写入");
            installButton.setEnabled(!processing);
        } else {
            apkNameView.setText("等待手机上传 APK…");
            apkMetaView.setText("点「打开二维码页面」，手机扫码后选择 APK 上传");
            apkIconView.setImageDrawable(defaultIcon);
            String last = lastResult;
            uploadStateView.setText(last != null ? last.replace("\n", " · ") : "尚无上传文件");
            installButton.setEnabled(false);
        }
    }
}
