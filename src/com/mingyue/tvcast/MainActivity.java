package com.mingyue.tvcast;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class MainActivity extends Activity {

    private static final int BG = 0xFF0F1115;
    private static final int CARD = 0xFF1D2230;
    private static final int CARD2 = 0xFF1A1E2A;
    private static final int TXT = 0xFFE8EAF0;
    private static final int DIM = 0xFF7B8398;
    private static final int ACC = 0xFF4F7CFF;
    private static final int GREEN = 0xFF3DDC84;
    private static final int RED = 0xFFFF6B5E;
    private static final int REQ_PICK = 1001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Dlna.Device device;
    private TextView devName, devSub, dot;
    private EditText input;
    private Button pushBtn;
    private LinearLayout recentBox;
    private TextView foot;
    private SharedPreferences sp;
    private WifiManager.MulticastLock lock;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sp = getSharedPreferences("tvcast", MODE_PRIVATE);
        CastLog.init(this);
        CastLog.i("启动", "App 启动，版本 " + versionName());
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                CastLog.e("崩溃", "线程 " + t.getName(), e);
                try { Thread.sleep(300); } catch (Exception ig) {}
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
        LocalServer.setContext(this);
        LocalServer.start();
        try {
            Intent svc = new Intent(this, CastService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Exception e) {
            CastLog.e("启动", "起前台服务失败", e);
        }
        buildUi();
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("tvcast");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (Exception ignored) {
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9001);
                }
            } catch (Exception ignored) {
            }
        }
        askIgnoreBattery();
        handleIntent(getIntent());
        scan();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handleIntent(i);
    }

    private void handleIntent(Intent i) {
        if (i == null) return;
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            String t = i.getStringExtra(Intent.EXTRA_TEXT);
            if (t != null && input != null) input.setText(t.trim());
        } else if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getDataString() != null) {
            if (input != null) input.setText(i.getDataString());
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (lock != null && lock.isHeld()) lock.release();
    }

    // ---------------- UI ----------------

    private LinearLayout card(int color) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        l.setBackground(g);
        return l;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private TextView tv(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(28), pad, dp(30));
        scroll.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 标题
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = tv("电视推送", 21, TXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView logBtn = tv("日志", 12, 0xFF6B7389);
        logBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        logBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showLog();
            }
        });
        titleRow.addView(logBtn);
        TextView rescan = tv("重新搜索", 13, ACC);
        rescan.setPadding(dp(10), dp(6), dp(4), dp(6));
        rescan.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                scan();
            }
        });
        titleRow.addView(rescan);
        root.addView(titleRow);
        root.addView(space(14));

        // 设备卡
        LinearLayout devCard = card(CARD);
        devCard.setPadding(dp(14), dp(13), dp(14), dp(13));
        devCard.setOrientation(LinearLayout.HORIZONTAL);
        devCard.setGravity(Gravity.CENTER_VERTICAL);
        dot = tv("●", 15, DIM);
        devCard.addView(dot);
        LinearLayout devText = new LinearLayout(this);
        devText.setOrientation(LinearLayout.VERTICAL);
        devName = tv("正在搜索电视…", 14, TXT);
        devName.setTypeface(Typeface.DEFAULT_BOLD);
        devSub = tv("同一 WiFi 下自动找", 11, DIM);
        devSub.setPadding(0, dp(3), 0, 0);
        devText.addView(devName);
        devText.addView(devSub);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.leftMargin = dp(10);
        devCard.addView(devText, lp);
        devCard.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                scan();
            }
        });
        root.addView(devCard);

        // 输入
        TextView label = tv("视频 / 直播链接", 11, DIM);
        label.setPadding(dp(2), dp(18), 0, dp(7));
        root.addView(label);

        EditText et = new EditText(this);
        et.setHint("贴一个 mp4 直链或抖音直播地址");
        et.setHintTextColor(0xFF5D6478);
        et.setTextColor(TXT);
        et.setTextSize(13);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setMinLines(3);
        et.setPadding(dp(13), dp(11), dp(13), dp(11));
        GradientDrawable eg = new GradientDrawable();
        eg.setColor(CARD);
        eg.setCornerRadius(dp(12));
        eg.setStroke(dp(1), 0xFF262C3D);
        et.setBackground(eg);
        input = et;
        root.addView(et);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        rowLp.topMargin = dp(12);
        root.addView(btnRow, rowLp);

        Button pasteBtn = new Button(this);
        pasteBtn.setText("粘贴");
        pasteBtn.setTextSize(15);
        pasteBtn.setTextColor(0xFFC9D0E0);
        pasteBtn.setAllCaps(false);
        GradientDrawable qg = new GradientDrawable();
        qg.setColor(CARD);
        qg.setCornerRadius(dp(13));
        qg.setStroke(dp(1), 0xFF2A3145);
        pasteBtn.setBackground(qg);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(dp(96), dp(50));
        qlp.rightMargin = dp(10);
        btnRow.addView(pasteBtn, qlp);
        pasteBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pasteClipboard();
            }
        });

        pushBtn = new Button(this);
        pushBtn.setText("推到电视播放");
        pushBtn.setTextSize(15);
        pushBtn.setTextColor(Color.WHITE);
        pushBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pushBtn.setAllCaps(false);
        pushBtn.setBackground(gradient());
        btnRow.addView(pushBtn, new LinearLayout.LayoutParams(0, dp(50), 1));
        pushBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pushUrl();
            }
        });

        TextView hint = tv("mp4 直链直接播；抖音等 FLV 直播由手机边转边送，电视不用联外网。",
                10, 0xFF5D6478);
        hint.setPadding(dp(2), dp(9), dp(2), 0);
        hint.setLineSpacing(dp(3), 1f);
        root.addView(hint);

        Button pick = new Button(this);
        pick.setText("选择手机里的视频");
        pick.setTextSize(14);
        pick.setTextColor(0xFFC9D0E0);
        pick.setAllCaps(false);
        GradientDrawable pg = new GradientDrawable();
        pg.setColor(CARD);
        pg.setCornerRadius(dp(13));
        pg.setStroke(dp(1), 0xFF2A3145);
        pick.setBackground(pg);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        klp.topMargin = dp(14);
        root.addView(pick, klp);
        pick.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("video/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivityForResult(i, REQ_PICK);
                } catch (Exception e) {
                    toast("这台手机没有文件选择器");
                }
            }
        });

        // 最近
        LinearLayout secRow = new LinearLayout(this);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        secRow.setPadding(dp(2), dp(22), dp(2), dp(4));
        TextView sec = tv("最近推送", 12, 0xFF9AA3B8);
        secRow.addView(sec, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView clear = tv("清空", 11, 0xFF4E5568);
        clear.setPadding(dp(8), dp(4), 0, dp(4));
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sp.edit().putString("recent", "").apply();
                renderRecent();
            }
        });
        secRow.addView(clear);
        root.addView(secRow);

        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(recentBox);

        foot = new TextView(this);
        foot.setTextColor(0xFF4E5568);
        foot.setTextSize(10);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(dp(2), dp(24), dp(2), 0);
        String ip = LocalServer.localIp();
        foot.setText("手机 " + (ip == null ? "未连 WiFi" : ip)
                + " · 中转端口 " + LocalServer.getPort());
        root.addView(foot);

        setContentView(scroll);
        renderRecent();
    }

    private GradientDrawable gradient() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF4F7CFF, 0xFF7A5CFF});
        g.setCornerRadius(dp(13));
        return g;
    }

    private View space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }

    /** 读剪贴板塞进输入框；有的系统要焦点才给读，读不到就提示手按 */
    private void pasteClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                toast("剪贴板是空的");
                return;
            }
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) {
                toast("剪贴板是空的");
                return;
            }
            CharSequence cs = cd.getItemAt(0).coerceToText(this);
            String text = cs == null ? "" : cs.toString().trim();
            if (text.isEmpty()) {
                toast("剪贴板是空的");
                return;
            }
            input.setText(text);
            input.setSelection(text.length());
            toast("已粘贴");
        } catch (Exception e) {
            toast("读不到剪贴板，长按输入框粘贴");
        }
    }

    private void showLog() {
        final String text = CastLog.tail(12000);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF14171F);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(10);
        tv.setTextColor(0xFFB8C0D0);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setPadding(dp(14), dp(14), dp(14), dp(14));
        tv.setTextIsSelectable(true);
        sv.addView(tv);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        Button exp = new Button(this);
        exp.setText("导出到 Download");
        exp.setAllCaps(false);
        exp.setTextSize(14);
        exp.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String where = CastLog.export(MainActivity.this);
                toast(where);
            }
        });
        box.addView(exp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        new android.app.AlertDialog.Builder(this)
                .setTitle("运行日志")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** 让系统别在后台把中转服务掐了 */
    private void askIgnoreBattery() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            String pkg = getPackageName();
            if (pm.isIgnoringBatteryOptimizations(pkg)) return;
            if (sp.getBoolean("askedBattery", false)) return;
            sp.edit().putBoolean("askedBattery", true).apply();
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + pkg));
            startActivity(i);
            CastLog.i("启动", "请求电池优化白名单");
        } catch (Exception e) {
            CastLog.e("启动", "申请白名单失败", e);
        }
    }

    private void updateNotify(String text) {
        try {
            CastService.notify(getApplicationContext(), "电视推送 · " + text);
        } catch (Exception ignored) {
        }
    }

    /** 把外网视频整个下到缓存里，转码要随机读 */
    private String download(String url, String name) {
        java.io.File dir = new java.io.File(getCacheDir(), "cast");
        dir.mkdirs();
        String safe = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        java.io.File f = new java.io.File(dir, System.currentTimeMillis() + "_" + safe);
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            long total = c.getContentLengthLong();
            java.io.InputStream in = c.getInputStream();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                fo.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pct = (int) (done * 100 / total);
                    if (pct % 10 == 0) updateNotify("下载中 " + pct + "%");
                }
            }
            fo.close();
            in.close();
            updateNotify("下载完成，开始推送");
            return f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void toast(final String s) {
        ui.post(new Runnable() {
            public void run() {
                Toast.makeText(MainActivity.this, s, Toast.LENGTH_SHORT).show();
            }
        });
    }

    // ---------------- 搜索 ----------------

    private void scan() {
        devName.setText("正在搜索电视…");
        devSub.setText("同一 WiFi 下自动找");
        dot.setTextColor(DIM);
        new Thread(new Runnable() {
            public void run() {
                final List<Dlna.Device> list = Dlna.discover(2500);
                if (list.isEmpty()) {
                    String saved = sp.getString("dev", "");
                    if (!saved.isEmpty()) {
                        Dlna.Device d = Dlna.probe(saved);
                        if (d != null) list.add(d);
                    }
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (list.isEmpty()) {
                            dot.setTextColor(RED);
                            devName.setText("没找到电视");
                            devSub.setText("确认电视和手机连着同一个 WiFi");
                            device = null;
                            return;
                        }
                        Dlna.Device prefer = list.get(0);
                        String saved = sp.getString("dev", "");
                        for (Dlna.Device d : list) {
                            if (d.addr.equals(saved)) prefer = d;
                        }
                        device = prefer;
                        dot.setTextColor(GREEN);
                        devName.setText(prefer.name.isEmpty() ? "电视" : prefer.name);
                        devSub.setText(prefer.addr + " · 已连接");
                        sp.edit().putString("dev", prefer.addr).apply();
                    }
                });
            }
        }).start();
    }

    // ---------------- 推送 ----------------

    private String guessMime(String u) {
        String s = u.toLowerCase();
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        if (s.endsWith(".ts")) return "video/mp2t";
        if (s.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
        if (s.endsWith(".mkv")) return "video/x-matroska";
        if (s.endsWith(".webm")) return "video/webm";
        if (s.endsWith(".flv")) return "video/x-flv";
        return "video/mp4";
    }

    private boolean looksLive(String u) {
        String s = u.toLowerCase();
        int q = s.indexOf('?');
        String base = q >= 0 ? s.substring(0, q) : s;
        if (base.endsWith(".flv")) return true;
        if (s.contains("pull-flv") || s.contains("pull-rtmp")) return true;
        if (s.contains("douyincdn.com") && s.contains("stream-")) return true;
        return false;
    }

    private void pushUrl() {
        final String u = input.getText().toString().trim();
        if (u.isEmpty()) {
            toast("先贴个链接");
            return;
        }
        if (device == null) {
            toast("还没找到电视，点上面重新搜索");
            scan();
            return;
        }
        pushBtn.setEnabled(false);
        pushBtn.setText("正在推送…");
        new Thread(new Runnable() {
            public void run() {
                final String msg;
                String finalUrl = u;
                String mime = "video/mp4";
                String title = u.length() > 60 ? u.substring(0, 60) : u;
                LocalServer.clearAll();
                LocalServer.Item it = new LocalServer.Item();

                // 抖音直播间分享链接：先换成直连地址，挑最高画质
                String realUrl = u;
                java.util.List<String> cands = null;
                if (DouyinLive.looksLikeShare(u)) {
                    pushBtn.setText("解析直播间…");
                    updateNotify("解析直播间…");
                    DouyinLive.Result dr = DouyinLive.resolve(u);
                    String best = dr.best();
                    if (best == null) {
                        done("没解析到直播流：可能没在直播，或链接已过期", false);
                        return;
                    }
                    cands = dr.candidates();

                    // or4「原画」不一定是 1080p：主播推 2K 时它就是 1920x1440，
                    // 电视（49UF6600）最高只吃 1920x1080，超了直接断连。
                    // 所以先挨个量一下，太高的档跳过。
                    pushBtn.setText("挑画质…");
                    updateNotify("看看哪档电视吃得下…");
                    java.util.List<String> fit = new java.util.ArrayList<>();
                    java.util.List<String> unknown = new java.util.ArrayList<>();
                    String pick = null;
                    for (String c : cands) {
                        if (pick != null) {
                            fit.add(c);
                            continue;
                        }
                        int[] wh = FlvProbe.probe(c);
                        if (wh == null) {
                            unknown.add(c);
                            continue;
                        }
                        if (FlvProbe.tooBig(wh[0], wh[1])) {
                            CastLog.i("推送", "跳过 " + wh[0] + "x" + wh[1] + "：电视解不了");
                            continue;
                        }
                        CastLog.i("推送", "选中 " + wh[0] + "x" + wh[1]);
                        pick = c;
                        fit.add(c);
                        fit.addAll(unknown);
                        unknown.clear();
                    }
                    if (pick == null) {
                        fit.clear();
                        fit.addAll(unknown);
                        if (fit.isEmpty()) {
                            fit.addAll(cands);      // 全都不合适，只能硬试
                            CastLog.e("推送", "没有一档在电视能力内，硬试");
                        }
                        pick = fit.get(0);
                    }
                    realUrl = pick;
                    cands = fit;
                    String qn = qualityOf(dr, pick);
                    title = (dr.title.isEmpty() ? "抖音直播" : dr.title) + " · " + qn;
                    CastLog.i("推送", "分享链接 -> " + qn + " 档，候选 " + cands.size() + " 个");
                }

                if (looksLive(realUrl)) {
                    it.liveUrl = realUrl;
                    it.liveUrls = cands;
                    it.title = title;
                    String token = UUID.randomUUID().toString().substring(0, 8);
                    String path = LocalServer.register(it, token);
                    String local = LocalServer.urlFor(path);
                    if (local == null) {
                        done("手机没连 WiFi，直播中转不了", false);
                        return;
                    }
                    finalUrl = local;
                    mime = "video/mp2t";
                } else if (realUrl.startsWith("http://") || realUrl.startsWith("https://")) {
                    pushBtn.setText("检查视频…");
                    updateNotify("检查视频…");
                    MediaProbe probe = Probe.remote(realUrl, null, 1080);
                    if (probe.result == MediaProbe.NEED_TRANSCODE) {
                        updateNotify("需要转码：" + probe.reason);
                        pushBtn.setText("下载中…");
                        String f = download(realUrl, title);
                        if (f == null) {
                            done("下载失败，链接可能过期了", false);
                            return;
                        }
                        it.transPath = f;
                        it.transcode = true;
                    } else {
                        it.proxyUrl = realUrl;
                    }
                    it.mime = guessMime(realUrl);
                    it.title = title;
                    String token = UUID.randomUUID().toString().substring(0, 8);
                    String path = LocalServer.register(it, token);
                    String local = LocalServer.urlFor(path);
                    if (local == null) {
                        done("手机没连 WiFi，视频中转不了", false);
                        return;
                    }
                    finalUrl = local;
                    mime = it.transcode ? "video/mp2t" : it.mime;
                    pushBtn.setText(it.transcode ? "正在推送（边转边播）…" : "正在推送…");
                }
                String r = Dlna.push(device, finalUrl, mime, title);
                msg = r.startsWith("OK") ? "已经在电视上播放了" : "电视没接：" + r;
                done(msg, r.startsWith("OK"));
                if (r.startsWith("OK")) {
                    addRecent(title.startsWith("抖音直播") || title.contains(" · ")
                            ? title : u, looksLive(realUrl) ? "直播" : "视频");
                }
            }

            void done(final String m, final boolean ok) {
                ui.post(new Runnable() {
                    public void run() {
                        pushBtn.setEnabled(true);
                        pushBtn.setText("推到电视播放");
                        toast(m);
                    }
                });
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        if (device == null) {
            toast("还没找到电视");
            return;
        }
        String name = "手机视频";
        long size = -1;
        String mime = "video/mp4";
        try {
            android.database.Cursor c = getContentResolver()
                    .query(uri, null, null, null, null);
            if (c != null) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (c.moveToFirst()) {
                    if (ni >= 0) name = c.getString(ni);
                    if (si >= 0) size = c.getLong(si);
                }
                c.close();
            }
            String t = getContentResolver().getType(uri);
            if (t != null && t.startsWith("video/")) mime = t;
        } catch (Exception ignored) {
        }
        LocalServer.clearAll();
        final MediaProbe probe = Probe.local(this, uri, mime, 1080);
        LocalServer.Item it = new LocalServer.Item();
        it.uri = uri;
        it.size = size;
        it.mime = mime;
        it.title = name;
        if (probe.result == MediaProbe.NEED_TRANSCODE) {
            it.transcode = true;
            mime = "video/mp2t";
            toast("这个要转码：" + probe.reason);
        }
        String token = UUID.randomUUID().toString().substring(0, 8);
        String path = LocalServer.register(it, token);
        final String local = LocalServer.urlFor(path);
        if (local == null) {
            toast("手机没连 WiFi，电视拿不到文件");
            return;
        }
        final String fname = name;
        pushBtn.setEnabled(false);
        pushBtn.setText("正在推送…");
        final String mimeFinal = mime;
        new Thread(new Runnable() {
            public void run() {
                String r = Dlna.push(device, local, mimeFinal, fname);
                final boolean ok = r.startsWith("OK");
                ui.post(new Runnable() {
                    public void run() {
                        pushBtn.setEnabled(true);
                        pushBtn.setText("推到电视播放");
                        toast(ok ? "已经在电视上播放了" : "电视没接：" + r);
                    }
                });
                if (ok) addRecent(fname, "手机文件");
            }
        }).start();
    }

    // ---------------- 最近记录 ----------------

    private void addRecent(String name, String kind) {
        String all = sp.getString("recent", "");
        List<String> lines = new ArrayList<>();
        lines.add(kind + "\t" + name);
        for (String s : all.split("\n")) {
            if (!s.trim().isEmpty() && lines.size() < 8) lines.add(s);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : lines) sb.append(s).append("\n");
        sp.edit().putString("recent", sb.toString()).apply();
        ui.post(new Runnable() {
            public void run() {
                renderRecent();
            }
        });
    }

    private void renderRecent() {
        if (recentBox == null) return;
        recentBox.removeAllViews();
        String all = sp.getString("recent", "");
        for (String line : all.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] p = line.split("\t", 2);
            String kind = p[0];
            String name = p.length > 1 ? p[1] : p[0];
            LinearLayout row = card(CARD2);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(13), dp(12), dp(13), dp(12));
            TextView ico = tv(kind.equals("直播") ? "●" : kind.equals("视频") ? "▶" : "▣",
                    15, kind.equals("直播") ? RED : kind.equals("视频") ? ACC : DIM);
            row.addView(ico);
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            TextView n = tv(name, 13, TXT);
            n.setSingleLine(true);
            n.setEllipsize(android.text.TextUtils.TruncateAt.END);
            TextView s = tv(kind, 11, 0xFF6B7389);
            s.setPadding(0, dp(3), 0, 0);
            t.addView(n);
            t.addView(s);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.leftMargin = dp(10);
            row.addView(t, lp);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    String txt = name;
                    if (txt.startsWith("http")) {
                        input.setText(txt);
                        toast("已填进输入框");
                    }
                }
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(9);
            recentBox.addView(row, rlp);
        }
    }

    /** 这个地址是哪个清晰度档 */
    static String qualityOf(DouyinLive.Result r, String url) {
        for (String q : DouyinLive.ORDER) {
            if (url != null && url.equals(r.urls.get(q))) return q;
        }
        return "?";
    }
}
