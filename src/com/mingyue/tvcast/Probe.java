package com.mingyue.tvcast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 从网上取一小段数据做探测（不下载整片） */
public class Probe {

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    private static byte[] get(String url, String range, int max) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            if (range != null) c.setRequestProperty("Range", range);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            while (bos.size() < max && (n = in.read(buf)) > 0) {
                bos.write(buf, 0, Math.min(n, max - bos.size()));
            }
            in.close();
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 探手机里的文件（只读开头一小段） */
    public static MediaProbe local(android.content.Context ctx, android.net.Uri uri,
                                   String mime, int maxSide) {
        byte[] head;
        try {
            java.io.InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) throw new java.io.IOException("打不开");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            int n;
            while (bos.size() < 2_000_000 && (n = in.read(buf)) > 0) {
                bos.write(buf, 0, Math.min(n, 2_000_000 - bos.size()));
            }
            in.close();
            head = bos.toByteArray();
        } catch (Exception e) {
            MediaProbe p = new MediaProbe();
            p.result = MediaProbe.NEED_TRANSCODE;
            p.reason = "读不了这个文件";
            return p;
        }
        boolean isTs = mime != null && mime.contains("mp2t");
        if (!isTs && head.length > 8 && (head[0] & 0xFF) == 0x47) isTs = true;
        if (isTs) return MediaProbe.fromTs(head).judge(maxSide);
        return MediaProbe.fromMp4(head).judge(maxSide);
    }

    /** 探一个网络地址：能播 / 要转码 */
    public static MediaProbe remote(String url, String mime, int maxSide) {
        byte[] head = get(url, "bytes=0-1999999", 2000000);
        if (head == null || head.length == 0) {
            MediaProbe p = new MediaProbe();
            p.reason = "拿不到数据，可能链接过期了";
            p.result = MediaProbe.NEED_TRANSCODE;
            return p;
        }
        boolean isTs = mime != null && mime.contains("mp2t");
        if (!isTs && head.length > 4) {
            // 看前 8 个字节猜容器
            String magic = new String(head, 4, Math.min(4, head.length - 4));
            if (!"ftyp".equals(magic) && !"moov".equals(magic) && !"free".equals(magic)
                    && !"mdat".equals(magic)) {
                if ((head[0] & 0xFF) == 0x47) isTs = true;
            }
        }
        if (isTs) {
            return MediaProbe.fromTs(head).judge(maxSide);
        }
        MediaProbe p = MediaProbe.fromMp4(head);
        if (p.videoCodec.isEmpty()) {
            // moov 可能在文件末尾，再取尾巴
            byte[] tail = get(url, "bytes=-2000000", 2000000);
            if (tail != null && tail.length > 0) {
                MediaProbe t = MediaProbe.fromMp4(tail);
                if (!t.videoCodec.isEmpty()) return t.judge(maxSide);
            }
        }
        return p.judge(maxSide);
    }
}
