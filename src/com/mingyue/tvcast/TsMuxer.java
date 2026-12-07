package com.mingyue.tvcast;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * MPEG-TS 封装器。输入：H.264 AnnexB 裸流 + AAC 裸帧。
 * 所有播放器（含这台老 webOS 电视）都吃这一套。
 */
public class TsMuxer {

    private static final int PID_PMT = 0x1000;
    private static final int PID_VIDEO = 0x100;
    private static final int PID_AUDIO = 0x101;

    private final OutputStream out;
    private int ccPat = -1, ccPmt = -1, ccSdt = -1, ccVideo = -1, ccAudio = -1;
    private boolean started;
    private int sampleRate = 44100, channels = 2, audioProfile = 2;

    public TsMuxer(OutputStream out) {
        this.out = out;
    }

    public void setAudioConfig(int sampleRate, int channels) {
        this.sampleRate = sampleRate > 0 ? sampleRate : 44100;
        this.channels = channels > 0 ? channels : 2;
    }

    public void writeVideo(byte[] annexb, long ptsUs, long dtsUs, boolean key)
            throws IOException {
        ensurePsi();
        byte[] pes = buildPes(0xE0, ptsUs / 11, dtsUs / 11, annexb, key);
        writePackets(PID_VIDEO, pes, dtsUs / 11, key);
    }

    public void writeAudio(byte[] aac, long ptsUs) throws IOException {
        ensurePsi();
        byte[] framed = adts(aac);
        long pts = ptsUs / 11;
        byte[] pes = buildPes(0xC0, pts, -1, framed, false);
        writePackets(PID_AUDIO, pes, pts, false);
    }

    public void flush() throws IOException {
        out.flush();
    }

    // ---------------- ADTS ----------------

    private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350};

    private byte[] adts(byte[] raw) {
        int frameLen = raw.length + 7;
        byte[] o = new byte[frameLen];
        int fi = 4;
        for (int i = 0; i < RATES.length; i++) {
            if (RATES[i] == sampleRate) {
                fi = i;
                break;
            }
        }
        o[0] = (byte) 0xFF;
        o[1] = (byte) 0xF1;
        o[2] = (byte) ((audioProfile << 6) | (fi << 2) | ((channels >> 2) & 0x01));
        o[3] = (byte) (((channels & 0x03) << 6) | ((frameLen >> 11) & 0x03));
        o[4] = (byte) ((frameLen >> 3) & 0xFF);
        o[5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
        o[6] = (byte) 0xFC;
        System.arraycopy(raw, 0, o, 7, raw.length);
        return o;
    }

    // ---------------- PSI ----------------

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

    /** 需要重发节目表时用（电视重连） */
    public void resetPsi() {
        started = false;
    }

    private static int bump(int cc) {
        return (cc + 1) & 0x0F;
    }

    private interface Body {
        int write(byte[] o, int p);
    }

    private static byte[] section(int tableId, int bodyLen, Body body) {
        byte[] t = new byte[3 + bodyLen + 4];
        int p = 0;
        t[p++] = (byte) tableId;
        t[p++] = (byte) (0xB0 | ((bodyLen >> 8) & 0x0F));
        t[p++] = (byte) (bodyLen & 0xFF);
        p = body.write(t, p);
        int crc = crc32(t, 0, p);         // 从 table_id 开始算
        t[p++] = (byte) (crc >>> 24);
        t[p++] = (byte) (crc >>> 16);
        t[p++] = (byte) (crc >>> 8);
        t[p++] = (byte) crc;
        byte[] o = new byte[p];
        System.arraycopy(t, 0, o, 0, p);
        return o;
    }

    private byte[] pat() {
        return section(0x00, 13, new Body() {
            public int write(byte[] o, int p) {
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xC1;
                o[p++] = 0x00; o[p++] = 0x00;
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) (0xE0 | (PID_PMT >> 8));
                o[p++] = (byte) (PID_PMT & 0xFF);
                return p;
            }
        });
    }

    private byte[] pmt() {
        return section(0x02, 23, new Body() {
            public int write(byte[] o, int p) {
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xC1;
                o[p++] = 0x00; o[p++] = 0x00;
                o[p++] = (byte) (0xE0 | (PID_VIDEO >> 8));
                o[p++] = (byte) (PID_VIDEO & 0xFF);
                o[p++] = (byte) 0xF0; o[p++] = 0x00;
                o[p++] = 0x1B;
                o[p++] = (byte) (0xE0 | (PID_VIDEO >> 8));
                o[p++] = (byte) (PID_VIDEO & 0xFF);
                o[p++] = (byte) 0xF0; o[p++] = 0x00;
                o[p++] = 0x0F;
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
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xC1;
                o[p++] = 0x00; o[p++] = 0x00;
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xFF;
                o[p++] = 0x00; o[p++] = 0x01;
                o[p++] = (byte) 0xFC;
                o[p++] = (byte) 0x80;
                o[p++] = 0x00; o[p++] = 0x00;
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
        pkt[4] = 0x00;
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        out.write(pkt, 0, 188);
    }

    // ---------------- PES ----------------

    private byte[] buildPes(int streamId, long pts, long dts, byte[] data, boolean key) {
        boolean both = dts >= 0;
        int hdrLen = both ? 10 : 5;
        int pesLen = data.length + 3 + hdrLen;
        byte[] pes = new byte[pesLen + 16];
        int p = 0;
        pes[p++] = 0;
        pes[p++] = 0;
        pes[p++] = 1;
        pes[p++] = (byte) streamId;
        if (streamId >= 0xE0) {          // 视频不定长
            pes[p++] = 0;
            pes[p++] = 0;
        } else {
            pes[p++] = (byte) ((pesLen >> 8) & 0xFF);
            pes[p++] = (byte) (pesLen & 0xFF);
        }
        pes[p++] = (byte) 0x84;          // data_alignment_indicator
        pes[p++] = (byte) (both ? 0xC0 : 0x80);
        pes[p++] = (byte) hdrLen;
        p = stamp(pes, p, both ? 0x30 : 0x20, pts);
        if (both) p = stamp(pes, p, 0x10, dts);
        System.arraycopy(data, 0, pes, p, data.length);
        p += data.length;
        byte[] o = new byte[p];
        System.arraycopy(pes, 0, o, 0, p);
        return o;
    }

    private static int stamp(byte[] o, int p, int prefix, long v) {
        o[p++] = (byte) (prefix | (((v >> 30) & 0x07) << 1) | 1);
        o[p++] = (byte) ((v >> 22) & 0xFF);
        o[p++] = (byte) ((((v >> 15) & 0x7F) << 1) | 1);
        o[p++] = (byte) ((v >> 7) & 0xFF);
        o[p++] = (byte) (((v & 0x7F) << 1) | 1);
        return p;
    }

    private void writePackets(int pid, byte[] pes, long pcr90, boolean rai) throws IOException {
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
            out.write(pkt, 0, 188);
            first = false;
        }
    }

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
}
