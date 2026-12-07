package com.mingyue.tvcast;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * FLV -> MPEG-TS 实时封装。只搬数据不解码。
 *
 * 关键点：PSI（PAT/PMT/SDT）的 CRC 必须从 table_id 算起、不含 pointer_field。
 * 算错整张表会被播放器丢弃，表现就是一直卡在"正在加载"。
 */
public class FlvTs {

    public interface Sink {
        void write(byte[] buf, int off, int len) throws IOException;
    }

    public interface Body {
        int write(byte[] out, int p);
    }

    private static final int PID_PMT = 0x1000;
    private static final int PID_VIDEO = 0x100;
    private static final int PID_AUDIO = 0x101;

    public boolean pes0, noAudio, audOff, psiKey, psiRepeat;

    /** 分辨超过电视能力就别硬塞了，直接抛出去让上面换档 */
    public boolean rejectBig = true;

    public static class TooBig extends IOException {
        public final int w, h;

        public TooBig(int w, int h) {
            super("分辨率 " + w + "x" + h + " 超过电视能力");
            this.w = w;
            this.h = h;
        }
    }

    private final Sink sink;
    private int ccPat = -1, ccPmt = -1, ccSdt = -1, ccVideo = -1, ccAudio = -1;
    private int nalLenSize = 4;
    private byte[] sps, pps;
    private int ascAot = -1, ascFreqIdx = -1, ascCh = -1;
    private boolean started, gotKey;
    private long timeBase = -1, lastPsi = -100000;

    public FlvTs(Sink sink) {
        this.sink = sink;
    }

    // ================= FLV =================

    public void run(InputStream in) throws IOException {
        byte[] hdr = readFully(in, 9);
        if (hdr[0] != 'F' || hdr[1] != 'L' || hdr[2] != 'V') throw new IOException("不是 FLV 流");
        int dataOffset = ((hdr[5] & 0xFF) << 24) | ((hdr[6] & 0xFF) << 16)
                | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
        if (dataOffset > 9) readFully(in, dataOffset - 9);
        readFully(in, 4);

        while (true) {
            try {
                byte[] th = readFully(in, 11);
                int type = th[0] & 0xFF;
                int size = ((th[1] & 0xFF) << 16) | ((th[2] & 0xFF) << 8) | (th[3] & 0xFF);
                long ts = ((th[4] & 0xFF) << 16) | ((th[5] & 0xFF) << 8) | (th[6] & 0xFF);
                ts |= ((long) (th[7] & 0xFF)) << 24;
                byte[] body = readFully(in, size);
                readFully(in, 4);
                if (type == 9) onVideo(body, ts);
                else if (type == 8) onAudio(body, ts);
            } catch (EOFException e) {
                return;
            }
        }
    }

    private void onVideo(byte[] b, long tsMs) throws IOException {
        if (b.length < 5) return;
        if ((b[0] & 0x0F) != 7) return;              // 只处理 AVC
        boolean key = ((b[0] & 0xF0) >> 4) == 1;
        int pktType = b[1] & 0xFF;
        int cts = ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 8) | (b[4] & 0xFF);
        if ((cts & 0x800000) != 0) cts |= 0xFF000000;   // 24 位有符号

        if (pktType == 0) {                          // 序列头：SPS/PPS
            parseAvcC(b, 5);
            if (rejectBig && sps != null) {
                int[] wh = FlvProbe.spsSize(sps);
                if (wh != null && FlvProbe.tooBig(wh[0], wh[1])) throw new TooBig(wh[0], wh[1]);
            }
            return;
        }
        if (pktType != 1) return;

        if (!gotKey && !key) return;                 // 从第一个关键帧起转，免得解码器找不到头
        if (key) {
            gotKey = true;
            if (psiKey) {
                started = false;
                ensurePsi();
            }
        }

        ByteArrayOutputStream au = new ByteArrayOutputStream(b.length + 64);
        if (!audOff) au.write(new byte[]{0, 0, 0, 1, 0x09, (byte) 0xF0});   // AUD
        if (key && sps != null && pps != null) {
            au.write(new byte[]{0, 0, 0, 1});
            au.write(sps);
            au.write(new byte[]{0, 0, 0, 1});
            au.write(pps);
        }
        int off = 5, n = nalLenSize;
        while (off + n <= b.length) {
            int len = 0;
            for (int i = 0; i < n; i++) len = (len << 8) | (b[off + i] & 0xFF);
            off += n;
            if (len <= 0 || off + len > b.length) break;
            au.write(new byte[]{0, 0, 0, 1});
            au.write(b, off, len);
            off += len;
        }

        long rel = relOf(tsMs);
        long dts = rel * 90L;
        long pts = (rel + cts) * 90L;
        if (pts < 0) pts = dts;
        if (psiRepeat && (rel - lastPsi) > 500) {
            lastPsi = rel;
            started = false;
            ensurePsi();
        }
        ensurePsi();
        writePes(PID_VIDEO, 0xE0, pts, dts, au.toByteArray(), key);
    }

    private void onAudio(byte[] b, long tsMs) throws IOException {
        if (noAudio) return;
        if (b.length < 3) return;
        if (((b[0] & 0xF0) >> 4) != 10) return;      // 只处理 AAC
        int pktType = b[1] & 0xFF;
        if (pktType == 0) {
            parseAsc(b, 2);
            return;
        }
        if (ascAot < 0) return;
        int rawLen = b.length - 2;
        byte[] frame = new byte[rawLen + 7];
        writeAdts(frame, rawLen + 7);
        System.arraycopy(b, 2, frame, 7, rawLen);
        long pts = relOf(tsMs) * 90L;
        ensurePsi();
        writePes(PID_AUDIO, 0xC0, pts, -1, frame, false);
    }

    private void parseAvcC(byte[] b, int off) {
        if (off + 7 > b.length) return;
        nalLenSize = (b[off + 4] & 0x03) + 1;
        int p = off + 5;
        int numSps = b[p++] & 0x1F;
        for (int i = 0; i < numSps && p + 2 <= b.length; i++) {
            int len = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
            p += 2;
            if (p + len > b.length) return;
            if (i == 0) {
                sps = new byte[len];
                System.arraycopy(b, p, sps, 0, len);
            }
            p += len;
        }
        if (p >= b.length) return;
        int numPps = b[p++] & 0xFF;
        for (int i = 0; i < numPps && p + 2 <= b.length; i++) {
            int len = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
            p += 2;
            if (p + len > b.length) return;
            if (i == 0) {
                pps = new byte[len];
                System.arraycopy(b, p, pps, 0, len);
            }
            p += len;
        }
    }

    private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350};

    private void parseAsc(byte[] b, int off) {
        if (off + 2 > b.length) return;
        int b0 = b[off] & 0xFF, b1 = b[off + 1] & 0xFF;
        int aot = b0 >> 3;
        if (aot == 31) {
            aot = 32 + (((b0 & 0x07) << 3) | (b1 >> 5));
            ascFreqIdx = (b1 >> 1) & 0x0F;
            ascCh = ((b1 & 0x01) << 3)
                    | ((b.length > off + 2 ? b[off + 2] & 0xFF : 0) >> 5);
        } else {
            ascFreqIdx = ((b0 & 0x07) << 1) | (b1 >> 7);
            ascCh = (b1 >> 3) & 0x0F;
        }
        ascAot = aot;
    }

    private void writeAdts(byte[] o, int frameLen) {
        int profile = Math.max(0, ascAot - 1) & 0x03;
        int fi = (ascFreqIdx >= 0 && ascFreqIdx < RATES.length) ? ascFreqIdx : 4;
        int ch = (ascCh > 0 && ascCh <= 7) ? ascCh : 2;
        o[0] = (byte) 0xFF;
        o[1] = (byte) 0xF1;
        o[2] = (byte) ((profile << 6) | (fi << 2) | ((ch >> 2) & 0x01));
        o[3] = (byte) (((ch & 0x03) << 6) | ((frameLen >> 11) & 0x03));
        o[4] = (byte) ((frameLen >> 3) & 0xFF);
        o[5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
        o[6] = (byte) 0xFC;
    }

    // ================= TS =================

    private long relOf(long ts) {
        if (timeBase < 0) timeBase = ts;
        long r = ts - timeBase;
        return r < 0 ? 0 : r;
    }

    private static int bump(int cc) {
        return (cc + 1) & 0x0F;
    }

    private void ensurePsi() throws IOException {
        if (started) return;
        started = true;
        ccSdt = bump(ccSdt);
        writeSection(0x11, sdt(), ccSdt);
        ccPat = bump(ccPat);
        writeSection(0x00, pat(), ccPat);
        ccPmt = bump(ccPmt);
        writeSection(PID_PMT, pmt(), ccPmt);
    }

    /** 组 PSI 段：table_id + section_length + body + CRC32（CRC 从 table_id 起算） */
    private static byte[] section(int tableId, int bodyLen, Body body) {
        byte[] tmp = new byte[3 + bodyLen + 4];
        int p = 0;
        tmp[p++] = (byte) tableId;
        tmp[p++] = (byte) (0xB0 | ((bodyLen >> 8) & 0x0F));
        tmp[p++] = (byte) (bodyLen & 0xFF);
        p = body.write(tmp, p);
        int crc = crc32(tmp, 0, p);      // 从 table_id 开始算，正确
        tmp[p++] = (byte) (crc >>> 24);
        tmp[p++] = (byte) (crc >>> 16);
        tmp[p++] = (byte) (crc >>> 8);
        tmp[p++] = (byte) crc;
        byte[] out = new byte[p];
        System.arraycopy(tmp, 0, out, 0, p);
        return out;
    }

    private byte[] pat() {
        return section(0x00, 13, new Body() {   // 5 + 4(program) + 4(crc)
            public int write(byte[] o, int p) {
                o[p++] = 0x00; o[p++] = 0x01;                    // transport_stream_id
                o[p++] = (byte) 0xC1;                             // version 0, current
                o[p++] = 0x00; o[p++] = 0x00;                     // section_number, last
                o[p++] = 0x00; o[p++] = 0x01;                     // program_number
                o[p++] = (byte) (0xE0 | (PID_PMT >> 8));
                o[p++] = (byte) (PID_PMT & 0xFF);
                return p;
            }
        });
    }

    private byte[] pmt() {
        return section(0x02, 23, new Body() {   // 9 + 5*2(流) + 4(crc)
            public int write(byte[] o, int p) {
                o[p++] = 0x00; o[p++] = 0x01;                     // program_number
                o[p++] = (byte) 0xC1;
                o[p++] = 0x00; o[p++] = 0x00;
                o[p++] = (byte) (0xE0 | (PID_VIDEO >> 8));        // PCR_PID
                o[p++] = (byte) (PID_VIDEO & 0xFF);
                o[p++] = (byte) 0xF0; o[p++] = 0x00;              // program_info_length
                o[p++] = 0x1B;                                    // H.264
                o[p++] = (byte) (0xE0 | (PID_VIDEO >> 8));
                o[p++] = (byte) (PID_VIDEO & 0xFF);
                o[p++] = (byte) 0xF0; o[p++] = 0x00;
                o[p++] = 0x0F;                                    // AAC/ADTS
                o[p++] = (byte) (0xE0 | (PID_AUDIO >> 8));
                o[p++] = (byte) (PID_AUDIO & 0xFF);
                o[p++] = (byte) 0xF0; o[p++] = 0x00;
                return p;
            }
        });
    }

    private byte[] sdt() {
        return section(0x42, 18, new Body() {
            public int write(byte[] o, int p) {
                o[p++] = 0x00; o[p++] = 0x01;                     // tsid
                o[p++] = (byte) 0xC1;
                o[p++] = 0x00; o[p++] = 0x00;
                o[p++] = 0x00; o[p++] = 0x01;                     // service_id
                o[p++] = (byte) 0xFF;                             // 无 desc
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xFC;                             // 无名字
                o[p++] = (byte) 0x80;
                o[p++] = 0x00; o[p++] = 0x00;                     // 无 provider
                return p;
            }
        });
    }

    private void writeSection(int pid, byte[] sec, int cc) throws IOException {
        byte[] pkt = new byte[188];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((pid >> 8) & 0x1F));
        pkt[2] = (byte) (pid & 0xFF);
        pkt[3] = (byte) (0x10 | cc);
        pkt[4] = 0x00;                                    // pointer_field
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        sink.write(pkt, 0, 188);
    }

    private void writePes(int pid, int streamId, long pts, long dts, byte[] data, boolean rai)
            throws IOException {
        boolean both = dts >= 0;
        int hdrLen = both ? 10 : 5;
        int pesLen = data.length + 3 + hdrLen;
        ByteArrayOutputStream pes = new ByteArrayOutputStream(pesLen + 16);
        pes.write(0);
        pes.write(0);
        pes.write(1);
        pes.write(streamId);
        if (pes0 || streamId >= 0xE0) {                   // 视频不定长，跟 ffmpeg 一致
            pes.write(0);
            pes.write(0);
        } else {
            pes.write((pesLen >> 8) & 0xFF);
            pes.write(pesLen & 0xFF);
        }
        pes.write(0x84);                                  // data_alignment_indicator
        pes.write(both ? 0xC0 : 0x80);
        pes.write(hdrLen);
        writeStamp(pes, both ? 0x30 : 0x20, pts);
        if (both) writeStamp(pes, 0x10, dts);
        pes.write(data, 0, data.length);
        writeTsPackets(pid, pes.toByteArray(), both ? dts : pts, rai);
    }

    private static void writeStamp(ByteArrayOutputStream o, int prefix, long v) {
        o.write(prefix | (int) (((v >> 30) & 0x07) << 1) | 1);
        o.write((int) ((v >> 22) & 0xFF));
        o.write((int) ((((v >> 15) & 0x7F) << 1) | 1));
        o.write((int) ((v >> 7) & 0xFF));
        o.write((int) (((v & 0x7F) << 1) | 1));
    }

    private void writeTsPackets(int pid, byte[] pes, long pcr90, boolean rai) throws IOException {
        int off = 0;
        boolean first = true;
        while (off < pes.length) {
            int remaining = pes.length - off;
            int cc = (pid == PID_VIDEO) ? (ccVideo = bump(ccVideo))
                                        : (ccAudio = bump(ccAudio));
            boolean pcr = first && pid == PID_VIDEO;
            int afMin = pcr ? 7 : 1;
            int afLen, take;
            if (!pcr && remaining >= 184) {
                afLen = 0;
                take = 184;
            } else {
                int cap = 184 - 1 - afMin;
                take = Math.min(remaining, cap);
                afLen = afMin + (cap - take);
            }
            byte[] pkt = new byte[188];
            pkt[0] = 0x47;
            pkt[1] = (byte) ((first ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
            pkt[2] = (byte) (pid & 0xFF);
            pkt[3] = (byte) ((afLen > 0 ? 0x30 : 0x10) | cc);
            int p = 4;
            if (afLen > 0) {
                pkt[p++] = (byte) afLen;
                pkt[p++] = (byte) ((pcr ? 0x10 : 0x00) | (first && rai ? 0x40 : 0x00));
                if (pcr) {
                    long base = pcr90;
                    pkt[p++] = (byte) ((base >> 25) & 0xFF);
                    pkt[p++] = (byte) ((base >> 17) & 0xFF);
                    pkt[p++] = (byte) ((base >> 9) & 0xFF);
                    pkt[p++] = (byte) ((base >> 1) & 0xFF);
                    pkt[p++] = (byte) (((base & 1) << 7) | 0x7E);
                    pkt[p++] = 0x00;
                }
                while (p < 5 + afLen) pkt[p++] = (byte) 0xFF;
            }
            System.arraycopy(pes, off, pkt, p, take);
            off += take;
            sink.write(pkt, 0, 188);
            first = false;
        }
    }

    /** MPEG-2 CRC32（多项式 0x04C11DB7） */
    private static int crc32(byte[] d, int from, int len) {
        int crc = 0xFFFFFFFF;
        for (int i = from; i < from + len; i++) {
            crc ^= (d[i] & 0xFF) << 24;
            for (int j = 0; j < 8; j++) {
                crc = (crc & 0x80000000) != 0 ? ((crc << 1) ^ 0x04C11DB7) : (crc << 1);
            }
        }
        return crc;
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return b;
    }

    /** 桌面测试：java FlvTs in.flv out.ts */
    public static void main(String[] a) throws Exception {
        final java.io.OutputStream out = new java.io.FileOutputStream(a[1]);
        FlvTs me = new FlvTs(new Sink() {
            public void write(byte[] b, int o, int l) throws IOException {
                out.write(b, o, l);
            }
        });
        me.pes0 = Boolean.getBoolean("flvts.pes0");
        me.noAudio = Boolean.getBoolean("flvts.noaudio");
        me.audOff = Boolean.getBoolean("flvts.audoff");
        me.psiKey = Boolean.getBoolean("flvts.psikey");
        me.psiRepeat = Boolean.getBoolean("flvts.psirepeat");
        me.run(new java.io.FileInputStream(a[0]));
        out.flush();
        out.close();
        System.out.println("done");
    }
}
