package com.mingyue.tvcast;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 手机上的小 HTTP 服务：把本地文件 / 转好的直播流喂给电视。
 * 电视只会认「一个网址」，所以本地视频也得先变成网址。
 */
public class LocalServer {

    public static class Item {
        public Uri uri;          // 本地文件（可为 null）
        public String liveUrl;   // 直播源（可为 null）
        public java.util.List<String> liveUrls;  // 直播源候选，按清晰度排好
        public String proxyUrl;  // 外网直链，由手机转发（可为 null）
        public String transPath; // 本地待转码文件的路径（可为 null）
        public boolean transcode;
        public String mime = "video/mp4";
        public long size = -1;
        public String title = "";
    }

    private static final Map<String, Item> ITEMS = new HashMap<>();
    private static Context appCtx;
    private static int port = 8898;
    private static boolean running;

    public static void setContext(Context c) {
        appCtx = c.getApplicationContext();
    }

    public static int getPort() {
        return port;
    }

    /** 注册一个可播的东西，返回它的路径（/f/xxx 或 /l/xxx） */
    public static String register(Item it, String token) {
        ITEMS.put(token, it);
        String prefix = it.liveUrl != null ? "/l/"
                : it.transcode ? "/t/"
                : (it.proxyUrl != null ? "/p/" : "/f/");
        return prefix + token;
    }

    public static void unregister(String token) {
        ITEMS.remove(token);
    }

    /** 换片子前清空，免得旧地址还留着被电视拿错 */
    public static void clearAll() {
        ITEMS.clear();
    }

    public static synchronized void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(port);
                    ss.setReuseAddress(true);
                } catch (IOException e) {
                    try {
                        ss = new ServerSocket(0);
                        port = ss.getLocalPort();
                    } catch (IOException e2) {
                        running = false;
                        return;
                    }
                }
                while (running) {
                    try {
                        final Socket s = ss.accept();
                        new Thread(new Runnable() {
                            public void run() {
                                try {
                                    handle(s);
                                } catch (Exception ignored) {
                                } finally {
                                    try { s.close(); } catch (Exception ignored) {}
                                }
                            }
                        }).start();
                    } catch (IOException e) {
                        // accept 出错就退出
                        break;
                    }
                }
            }
        }, "localserver");
        t.setDaemon(true);
        t.start();
    }

    /** 手机在局域网里的地址；拿不到就返回 null */
    public static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName();
                if (n.startsWith("rmnet") || n.startsWith("tun") || n.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String urlFor(String path) {
        String ip = localIp();
        return ip == null ? null : "http://" + ip + ":" + port + path;
    }

    // ---------------- HTTP ----------------

    private static void handle(Socket s) throws IOException {
        s.setSoTimeout(15000);
        PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(s.getInputStream()), 4096);
        String reqLine = line(in);
        if (reqLine == null || reqLine.isEmpty()) return;
        String[] parts = reqLine.split(" ");
        if (parts.length < 2) return;
        String method = parts[0];
        String path = parts[1];
        Map<String, String> h = new HashMap<>();
        String l;
        while ((l = line(in)) != null && !l.isEmpty()) {
            int i = l.indexOf(':');
            if (i > 0) h.put(l.substring(0, i).trim().toLowerCase(), l.substring(i + 1).trim());
        }

        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        String token = clean.substring(clean.lastIndexOf('/') + 1);
        Item it = ITEMS.get(token);
        OutputStream out = s.getOutputStream();
        if (it == null) {
            head(out, "404 Not Found", "text/plain", -1, null, false);
            out.write("not found".getBytes());
            out.flush();
            return;
        }
        if (it.liveUrl != null) {
            serveLive(it, method, out);
        } else if (it.transcode) {
            serveTranscode(it, method, out);
        } else if (it.proxyUrl != null) {
            serveProxy(it, method, h.get("range"), out);
        } else {
            serveFile(it, method, h.get("range"), out);
        }
    }

    private static void head(OutputStream out, String status, String mime, long len,
                             String extra, boolean noLength) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append("\r\n");
        sb.append("Content-Type: ").append(mime).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("transferMode.dlna.org: ").append("Streaming").append("\r\n");
        sb.append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;")
          .append("DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n");
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n");
        if (extra != null) sb.append(extra);
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
    }

    private static void serveFile(Item it, String method, String range, OutputStream out)
            throws IOException {
        long size = it.size;
        long start = 0, end = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && size > 0) {
            String r = range.substring(6).trim();
            int dash = r.indexOf('-');
            try {
                if (dash > 0) {
                    start = Long.parseLong(r.substring(0, dash));
                    String e = r.substring(dash + 1);
                    if (!e.isEmpty()) end = Math.min(Long.parseLong(e), size - 1);
                } else if (dash == 0) {
                    long tail = Long.parseLong(r.substring(1));
                    start = Math.max(0, size - tail);
                }
                partial = true;
            } catch (Exception ex) {
                partial = false;
                start = 0;
                end = size - 1;
            }
        }
        if (partial) {
            head(out, "206 Partial Content", it.mime, end - start + 1,
                    "Content-Range: bytes " + start + "-" + end + "/" + size + "\r\n", false);
        } else {
            head(out, "200 OK", it.mime, size, null, false);
        }
        if ("HEAD".equals(method)) {
            out.flush();
            return;
        }
        InputStream fin = open(it);
        if (fin == null) return;
        try {
            long skip = start;
            while (skip > 0) {
                long s = fin.skip(skip);
                if (s <= 0) break;
                skip -= s;
            }
            byte[] buf = new byte[64 * 1024];
            long remain = end - start + 1;
            while (remain > 0) {
                int want = (int) Math.min(buf.length, remain);
                int n = fin.read(buf, 0, want);
                if (n < 0) break;
                out.write(buf, 0, n);
                out.flush();
                remain -= n;
            }
        } finally {
            try { fin.close(); } catch (Exception ignored) {}
        }
    }

    private static InputStream open(Item it) {
        try {
            if (it.uri != null) return appCtx.getContentResolver().openInputStream(it.uri);
            return new FileInputStream(new File(it.uri == null ? "" : it.uri.toString()));
        } catch (Exception e) {
            return null;
        }
    }

    /** 外网直链：手机去拉，再喂给电视（电视连不上外网）。Range 原样透传，电视能拖进度 */
    private static void serveProxy(Item it, String method, String range, OutputStream out)
            throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(it.proxyUrl).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            if (range != null) c.setRequestProperty("Range", range);

            int code = c.getResponseCode();
            if (code == 416) {
                head(out, "416 Range Not Satisfiable", it.mime, -1, null, true);
                out.flush();
                return;
            }
            long total = c.getContentLengthLong();
            String cr = c.getHeaderField("Content-Range");
            int status = c.getResponseCode();
            String line = status == 206 ? "206 Partial Content" : "200 OK";
            long sendLen;
            if (status == 206 && cr != null && cr.contains("/")) {
                // bytes a-b/total
                try {
                    long a = Long.parseLong(cr.substring(cr.indexOf(' ') + 1, cr.indexOf('-')).trim());
                    long b = Long.parseLong(cr.substring(cr.indexOf('-') + 1, cr.indexOf('/')).trim());
                    sendLen = b - a + 1;
                } catch (Exception e) {
                    sendLen = total;
                }
            } else {
                sendLen = total;
            }
            head(out, line, it.mime, sendLen,
                    cr != null ? "Content-Range: " + cr + "\r\n" : null, sendLen < 0);
            if ("HEAD".equals(method)) {
                out.flush();
                return;
            }
            InputStream in = c.getInputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Exception e) {
            // 上游断了就算了
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 边转边送：解码→缩放→硬编码→封 TS，直接写到电视那条连接上 */
    private static void serveTranscode(Item it, String method, OutputStream out) throws IOException {
        CastLog.i("服务", "电视来取转码流 " + method + " uri=" + it.uri + " path=" + it.transPath);
        head(out, "200 OK", "video/mp2t", -1, null, true);
        if ("HEAD".equals(method)) {
            out.flush();
            return;
        }
        try {
            Transcoder t = new Transcoder(appCtx, it.uri, it.transPath, 1080, 2_500_000, out,
                    new Transcoder.Progress() {
                        public void onProgress(int pct, String text) {
                            CastService.notify(appCtx, "电视推送 · " + text);
                        }
                    });
            t.run();
            CastService.notify(appCtx, "电视推送 · 转码完成");
        } catch (Exception e) {
            CastLog.e("服务", "转码失败", e);
            CastService.notify(appCtx, "电视推送 · 转码失败，点开看日志");
        }
    }

    private static void serveLive(Item it, String method, OutputStream out) throws IOException {
        java.util.List<String> cands = it.liveUrls;
        if (cands == null || cands.isEmpty()) {
            cands = new java.util.ArrayList<>();
            if (it.liveUrl != null) cands.add(it.liveUrl);
        }
        if ("HEAD".equals(method)) {
            head(out, "200 OK", "video/mp2t", -1, null, true);
            out.flush();
            return;
        }

        // 响应头压到最后再发：哪一档都得先过分辨率这一关，
        // 不合格的话电视那边什么都还没收到，换档它完全察觉不到。
        final boolean[] hdrSent = {false};

        for (int i = 0; i < cands.size(); i++) {
            String cand = cands.get(i);
            HttpURLConnection c = null;
            InputStream in = null;
            try {
                CastLog.i("直播", "尝试第 " + (i + 1) + " 档 " + cand.substring(0, Math.min(60, cand.length())));
                c = (HttpURLConnection) new URL(cand).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
                c.setRequestProperty("Referer", "https://live.douyin.com/");
                in = c.getInputStream();
                CastLog.i("直播", "第 " + (i + 1) + " 档连上了");

                FlvTs ts = new FlvTs(new FlvTs.Sink() {
                    public void write(byte[] b, int o, int l) throws IOException {
                        if (!hdrSent[0]) {
                            hdrSent[0] = true;
                            head(out, "200 OK", "video/mp2t", -1, null, true);
                        }
                        out.write(b, o, l);
                        out.flush();
                    }
                });
                ts.psiRepeat = true;
                ts.run(in);
                CastLog.i("直播", "第 " + (i + 1) + " 档播完了");
                return;
            } catch (FlvTs.TooBig tb) {
                CastLog.i("直播", "第 " + (i + 1) + " 档 " + tb.w + "x" + tb.h
                        + " 电视解不了，换下一档");
                if (hdrSent[0]) {
                    CastLog.e("直播", "已经开始推了才发现太大，只能停");
                    return;
                }
            } catch (Exception e) {
                if (hdrSent[0]) {
                    CastLog.e("直播", "推流中断", e);
                    return;
                }
                CastLog.e("直播", "第 " + (i + 1) + " 档失败：" + e);
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (c != null) c.disconnect();
            }
        }
        if (!hdrSent[0]) {
            CastLog.e("直播", "所有档位都连不上");
            head(out, "200 OK", "video/mp2t", -1, null, true);
            out.flush();
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) break;
        }
        if (c < 0 && sb.length() == 0) return null;
        return sb.toString();
    }
}
