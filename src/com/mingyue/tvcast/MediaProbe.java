package com.mingyue.tvcast;

/**
 * 只看文件头判断电视能不能直接播：编码、分辨率。不解码、不下整片。
 */
public class MediaProbe {

    public static final int OK_DIRECT = 0;
    public static final int NEED_TRANSCODE = 1;
    public static final int UNKNOWN = 2;

    public String videoCodec = "";
    public String audioCodec = "";
    public int width, height;
    public int result = UNKNOWN;
    public String reason = "";

    public static boolean isH264(String c) {
        return "avc1".equals(c) || "avc3".equals(c) || "0x1b".equals(c);
    }

    public static boolean isHevc(String c) {
        return "hvc1".equals(c) || "hev1".equals(c) || "0x24".equals(c);
    }

    public static boolean isAac(String c) {
        return "mp4a".equals(c) || "0x0f".equals(c);
    }

    public MediaProbe judge(int maxSide) {
        if (isHevc(videoCodec)) {
            result = NEED_TRANSCODE;
            reason = "H.265 编码，电视解不了";
            return this;
        }
        if (!videoCodec.isEmpty() && !isH264(videoCodec)) {
            result = NEED_TRANSCODE;
            reason = "编码 " + videoCodec + "，电视只认 H.264";
            return this;
        }
        if (!audioCodec.isEmpty() && !isAac(audioCodec) && !"mp3".equals(audioCodec)) {
            result = NEED_TRANSCODE;
            reason = "音频 " + audioCodec + "，得转成 AAC";
            return this;
        }
        if (width > 0 && Math.max(width, height) > maxSide) {
            result = NEED_TRANSCODE;
            reason = width + "x" + height + " 太大";
            return this;
        }
        result = OK_DIRECT;
        reason = width > 0 ? (width + "x" + height + " " + videoCodec) : "看不出问题，直接试";
        return this;
    }

    // ---------------- MP4 ----------------

    public static MediaProbe fromMp4(byte[] b) {
        MediaProbe p = new MediaProbe();
        int moov = indexOf(b, new byte[]{'m','o','o','v'}, 0);
        if (moov < 4) return p;
        int moovStart = moov - 4;
        int moovSize = readInt(b, moovStart);
        int moovEnd = Math.min(b.length, moovStart + Math.max(8, moovSize));
        int stsd = findBox(b, moovStart + 8, moovEnd, "stsd", 6);
        if (stsd < 0) return p;
        int entry = stsd + 8;          // 跳过 version/flags 和 entry_count
        if (entry + 36 > b.length) return p;
        String type = new String(b, entry + 4, 4);
        p.videoCodec = type;
        if (isH264(type) || isHevc(type)) {
            p.width = readShort(b, entry + 32);
            p.height = readShort(b, entry + 34);
        }
        int a = findAudioEntry(b, moovStart + 8, moovEnd);
        if (a > 0) p.audioCodec = new String(b, a + 4, 4);
        return p;
    }

    private static int findAudioEntry(byte[] b, int from, int to) {
        int p = from;
        while (p + 8 <= to && p + 8 < b.length) {
            int size = readInt(b, p);
            if (size < 8) break;
            String t = new String(b, p + 4, 4);
            if ("trak".equals(t)) {
                int stsd = findBox(b, p + 8, Math.min(to, p + size), "stsd", 6);
                if (stsd >= 0) {
                    int entry = stsd + 8;
                    if (entry + 8 < b.length) {
                        String e = new String(b, entry + 4, 4);
                        if (!isH264(e) && !isHevc(e)) return entry;
                    }
                }
            }
            p += size;
        }
        return -1;
    }

    private static int findBox(byte[] b, int from, int to, String name, int depth) {
        int p = from;
        int guard = withins(to, b.length);
        while (p + 8 <= guard) {
            int size = readInt(b, p);
            if (size < 8) return -1;
            String t = new String(b, p + 4, 4);
            if (t.equals(name)) return p + 8;
            if (depth > 0) {
                int inner = findBox(b, p + 8, Math.min(guard, p + size), name, depth - 1);
                if (inner >= 0) return inner;
            }
            p += size;
        }
        return -1;
    }

    private static int withins(int a, int b) { return Math.min(a, b); }

    // ---------------- TS ----------------

    public static MediaProbe fromTs(byte[] b) {
        MediaProbe p = new MediaProbe();
        int i = 0;
        while (i + 188 <= b.length) {
            if ((b[i] & 0xFF) != 0x47) { i++; continue; }
            int pid = ((b[i + 1] & 0x1F) << 8) | (b[i + 2] & 0xFF);
            int pusi = (b[i + 1] >> 6) & 1;
            if (pusi == 1 && pid != 0 && pid != 0x11) {
                int off = i + 4;
                if (((b[i + 3] >> 4) & 2) != 0) off += 1 + (b[i + 4] & 0xFF);
                int t = off + 1;                      // 跳过 pointer_field
                if (t + 12 < b.length && (b[t] & 0xFF) == 0x02) {
                    int secLen = ((b[t + 1] & 0x0F) << 8) | (b[t + 2] & 0xFF);
                    int end = Math.min(b.length, t + 3 + secLen - 4);
                    int infoLen = ((b[t + 10] & 0x0F) << 8) | (b[t + 11] & 0xFF);
                    int q = t + 12 + infoLen;
                    while (q + 5 <= end) {
                        int st = b[q] & 0xFF;
                        String code = String.format("0x%02x", st);
                        if ((st == 0x1B || st == 0x24 || st == 0x01 || st == 0x02) && p.videoCodec.isEmpty()) {
                            p.videoCodec = code;
                        } else if ((st == 0x0F || st == 0x03 || st == 0x04) && p.audioCodec.isEmpty()) {
                            p.audioCodec = code;
                        }
                        int esLen = ((b[q + 3] & 0x0F) << 8) | (b[q + 4] & 0xFF);
                        q += 5 + esLen;
                    }
                    return p;
                }
            }
            i += 188;
        }
        return p;
    }

    // ---------------- 小工具 ----------------

    private static int readInt(byte[] b, int p) {
        if (p < 0 || p + 4 > b.length) return 0;
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16)
                | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    private static int readShort(byte[] b, int p) {
        if (p < 0 || p + 2 > b.length) return 0;
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private static int indexOf(byte[] b, byte[] pat, int from) {
        outer:
        for (int i = Math.max(0, from); i + pat.length <= b.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (b[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
