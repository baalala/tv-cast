package com.mingyue.tvcast;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 快速看一眼直播流的分辨率。
 *
 * 只读 FLV 文件头 + 第一个 AVC 序列头里的 SPS，从 SPS 里算宽高，不碰一个像素。
 * 为什么要这个：抖音的 or4「原画」档不一定是 1080p，主播推 2K/4K 时它就是
 * 1920x1440 甚至 1440x2560，而电视（49UF6600）最高只吃得下 1920x1080，
 * 超了一点都直接断连。所以推之前先量一下，太高的档干脆不选。
 */
public class FlvProbe {

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    /** 电视能吃下的最大像素数（1920x1080） */
    public static final long MAX_PIXELS = 1920L * 1080L;
    public static final int MAX_HEIGHT = 1080;

    /** 超过电视能力没有 */
    public static boolean tooBig(int w, int h) {
        return h > MAX_HEIGHT || (long) w * h > MAX_PIXELS;
    }

    /** 连上去量一下，读不到就返回 null */
    public static int[] probe(String url) {
        HttpURLConnection c = null;
        InputStream in = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", "https://live.douyin.com/");
            in = new BufferedInputStream(c.getInputStream(), 64 * 1024);

            byte[] hdr = readN(in, 9);
            if (hdr == null || hdr[0] != 'F' || hdr[1] != 'L' || hdr[2] != 'V') return null;
            int off = ((hdr[5] & 0xFF) << 24) | ((hdr[6] & 0xFF) << 16)
                    | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
            if (off > 9) skipN(in, off - 9);
            skipN(in, 4);

            for (int i = 0; i < 80; i++) {
                byte[] th = readN(in, 11);
                if (th == null) return null;
                int type = th[0] & 0xFF;
                int size = ((th[1] & 0xFF) << 16) | ((th[2] & 0xFF) << 8) | (th[3] & 0xFF);
                if (size < 0) return null;
                if (type == 9) {
                    byte[] b = readN(in, size);
                    if (b == null) return null;
                    if (b.length > 5 && (b[0] & 0x0F) == 7 && (b[1] & 0xFF) == 0) {
                        byte[] sps = firstSps(b, 5);
                        if (sps != null) {
                            int[] wh = spsSize(sps);
                            if (wh != null) return wh;
                        }
                    }
                } else {
                    skipN(in, size);
                }
                skipN(in, 4);
            }
            return null;
        } catch (Exception e) {
            CastLog.i("探测", "量不到分辨率：" + e);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (c != null) c.disconnect();
        }
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r <= 0) return null;
            got += r;
        }
        return b;
    }

    private static void skipN(InputStream in, long n) throws IOException {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                if (in.read() < 0) return;
                s = 1;
            }
            n -= s;
        }
    }

    /** 从 avcC 配置里把第一组 SPS 抠出来 */
    private static byte[] firstSps(byte[] b, int off) {
        if (off + 7 > b.length) return null;
        int p = off + 5;
        int numSps = b[p++] & 0x1F;
        if (numSps < 1) return null;
        if (p + 2 > b.length) return null;
        int len = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
        p += 2;
        if (len <= 0 || p + len > b.length) return null;
        byte[] sps = new byte[len];
        System.arraycopy(b, p, sps, 0, len);
        return sps;
    }

    // ---------------- SPS -> 宽高 ----------------

    private static class Bits {
        private final byte[] d;
        private int pos;

        Bits(byte[] d, int start) { this.d = d; this.pos = start; }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int idx = pos >> 3;
                if (idx >= d.length) return -1;
                v = (v << 1) | ((d[idx] >> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }

        /** 无符号指数哥伦布 */
        int ue() {
            int zeros = 0;
            while (true) {
                int b = u(1);
                if (b < 0) return -1;
                if (b == 1) break;
                zeros++;
                if (zeros > 32) return -1;
            }
            if (zeros == 0) return 0;
            int v = u(zeros);
            if (v < 0) return -1;
            return (1 << zeros) - 1 + v;
        }

        /** 有符号指数哥伦布 */
        int se() {
            int k = ue();
            if (k < 0) return 0;
            int v = (k + 1) / 2;
            return (k & 1) != 0 ? v : -v;
        }
    }

    static int[] spsSize(byte[] sps) {
        try {
            // 去掉防竞争字节 00 00 03
            byte[] u = unescape(sps);
            // 开头那个字节是 NAL 头（0x67），不是 SPS 内容
            int start = (u.length > 0 && (u[0] & 0x1F) == 7) ? 8 : 0;
            Bits br = new Bits(u, start);
            int profile = br.u(8);
            if (profile < 0) return null;
            br.u(8);                       // constraint flags
            br.u(8);                       // level
            br.ue();                       // sps id
            int chroma = 1;
            if (isHigh(profile)) {
                chroma = br.ue();
                if (chroma == 3) br.u(1);
                br.ue();                   // bit_depth_luma
                br.ue();                   // bit_depth_chroma
                br.u(1);                   // qpprime
                if (br.u(1) == 1) {        // 缩放矩阵
                    int n = chroma == 3 ? 12 : 8;
                    for (int i = 0; i < n; i++) {
                        if (br.u(1) == 1) scalingList(br, i < 6 ? 16 : 64);
                    }
                }
            }
            br.ue();                       // log2_max_frame_num_minus4
            int poc = br.ue();
            if (poc == 0) {
                br.ue();
            } else if (poc == 1) {
                br.u(1);
                br.se();
                br.se();
                int n = br.ue();
                for (int i = 0; i < n; i++) br.se();
            }
            br.ue();                       // max_num_ref_frames
            br.u(1);                       // gaps_in_frame_num
            int wMbs = br.ue() + 1;
            int hMap = br.ue() + 1;
            int fmo = br.u(1);
            if (fmo == 0) br.u(1);
            br.u(1);                       // direct_8x8
            int crop = br.u(1);
            int cl = 0, cr = 0, ct = 0, cb = 0;
            if (crop == 1) {
                cl = br.ue();
                cr = br.ue();
                ct = br.ue();
                cb = br.ue();
            }
            int subW = chroma == 3 ? 1 : 2;
            int subH = (chroma == 1) ? 2 : 1;
            int w = wMbs * 16 - (cl + cr) * subW;
            int h = (2 - fmo) * hMap * 16 - (ct + cb) * subH;
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null;
            return new int[]{w, h};
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isHigh(int p) {
        return p == 100 || p == 110 || p == 122 || p == 244 || p == 44
                || p == 83 || p == 86 || p == 118 || p == 128
                || p == 138 || p == 139 || p == 134 || p == 135;
    }

    private static void scalingList(Bits br, int size) {
        int last = 8, next = 8;
        for (int i = 0; i < size; i++) {
            if (next != 0) {
                int d = br.se();
                next = (last + d + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }

    private static byte[] unescape(byte[] s) {
        byte[] out = new byte[s.length];
        int n = 0;
        int zeros = 0;
        for (int i = 0; i < s.length; i++) {
            int b = s[i] & 0xFF;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out[n++] = s[i];
            zeros = (b == 0) ? zeros + 1 : 0;
        }
        byte[] r = new byte[n];
        System.arraycopy(out, 0, r, 0, n);
        return r;
    }
}
