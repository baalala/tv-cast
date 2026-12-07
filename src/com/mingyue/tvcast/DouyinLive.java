package com.mingyue.tvcast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抖音直播间分享链接 -> 高清 FLV 地址。
 *
 * 分享页 HTML 里本身就带着六档清晰度的地址，抓出来挑最高的那档。
 * 注意：链接带签名，路径里的 _ld 不能手改成 _hd，改了会 403。
 */
public class DouyinLive {

    private static final String TAG = "抖音";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36";

    /** 从好到差 */
    public static final String[] ORDER = {"or4", "uhd", "hd", "sd", "ld", "md"};

    public static class Result {
        public String title = "";
        public Map<String, String> urls = new LinkedHashMap<>();

        /** 按清晰度排好序的候选地址，前面的挂了就试后面的 */
        public java.util.List<String> candidates() {
            java.util.List<String> out = new java.util.ArrayList<>();
            for (String q : ORDER) {
                String u = urls.get(q);
                if (u != null && !u.isEmpty()) out.add(u);
            }
            return out;
        }

        public String best() {
            for (String q : ORDER) {
                if (urls.containsKey(q)) return urls.get(q);
            }
            return null;
        }

        public String bestQuality() {
            for (String q : ORDER) {
                if (urls.containsKey(q)) return q;
            }
            return null;
        }
    }

    /** 从一整段分享文字里把网址抠出来（用户常常整段粘） */
    public static String extractUrl(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("https?://[^\\s\u4e00-\u9fa5\u3000-\u303f\uff00-\uffef]+")
                .matcher(text);
        String best = null;
        while (m.find()) {
            String u = m.group(0).replaceAll("[,，。;；）)】]+$", "");
            if (best == null) best = u;
            // 优先要抖音的
            if (u.contains("douyin.com")) return u;
        }
        return best;
    }

    /** 是不是抖音直播分享链接 */
    public static boolean looksLikeShare(String s) {
        if (s == null) return false;
        String t = s.toLowerCase();
        return t.contains("v.douyin.com") || t.contains("live.douyin.com")
                || t.contains("iesdouyin.com/share/live");
    }

    private static String fetch(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", "https://live.douyin.com/");
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0 && total < 4_000_000) {
                bos.write(buf, 0, n);
                total += n;
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            CastLog.e(TAG, "取页面失败 " + url, e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 解析分享页，六档地址全抓出来 */
    public static Result parse(String page) {
        Result r = new Result();
        if (page == null) return r;

        // 页面里的 JSON 套了好几层转义，一层层剥
        String s = page;
        for (int i = 0; i < 6; i++) {
            s = s.replace("\\\\", "\\").replace("\\\"", "\"").replace("\\u0026", "&");
        }

        Matcher m = Pattern.compile(
                "https?://pull-[^\"\\s\\\\]*?stream-\\d+_([a-z0-9]+)\\.flv\\?[^\"\\s\\\\]*")
                .matcher(s);
        while (m.find()) {
            String q = m.group(1);
            String u = m.group(0);
            String old = r.urls.get(q);
            if (old == null || u.length() > old.length()) r.urls.put(q, u);
        }

        Matcher t = Pattern.compile("\"nickname\"\\s*:\\s*\"([^\"]+)\"").matcher(s);
        if (t.find()) r.title = t.group(1);
        return r;
    }

    /** 一步到位：分享链接 -> 最高画质地址 */
    public static Result resolve(String shareUrl) {
        String url = extractUrl(shareUrl);
        if (url == null) url = shareUrl.trim();
        CastLog.i(TAG, "解析分享链接 " + url);
        String page = fetch(url);
        if (page == null || page.isEmpty()) {
            CastLog.e(TAG, "页面是空的（链接过期或需要登录）");
            return new Result();
        }
        CastLog.i(TAG, "页面 " + page.length() + " 字节");
        Result r = parse(page);
        CastLog.i(TAG, "主播=" + r.title + " 抓到档位=" + r.urls.keySet());
        return r;
    }
}
