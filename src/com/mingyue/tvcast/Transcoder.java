package com.mingyue.tvcast;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 硬解码 -> (Surface) -> 硬编码 H.264 + AAC -> MPEG-TS。
 * 视频和音频各用一个 MediaExtractor，混用一个会读错样本。
 */
public class Transcoder {

    public interface Progress {
        void onProgress(int percent, String text);
    }

    private static final String TAG = "转码";
    private static final long TIMEOUT = 10000;

    private final Context ctx;
    private final Uri uri;
    private final String path;
    private final int maxSide;
    private final int videoBitrate;
    private final OutputStream out;
    private final Progress cb;

    private final TsMuxer muxer;
    private byte[] spsPps;
    private boolean sentConfig;

    private long videoBaseUs = -1;
    private long audioBaseUs = -1;
    private long audioOffsetUs = 0;
    private long lastVideoUs = 0;

    private final List<long[]> pendPts = new ArrayList<>();
    private final List<byte[]> pendData = new ArrayList<>();

    private final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    private long pcmPtsUs;
    private int pcmFrameBytes = 4;
    private boolean audioEos, audioEosSent;

    public Transcoder(Context ctx, Uri uri, String path, int maxSide, int videoBitrate,
                      OutputStream out, Progress cb) {
        this.ctx = ctx;
        this.uri = uri;
        this.path = path;
        this.maxSide = maxSide;
        this.videoBitrate = videoBitrate;
        this.out = out;
        this.cb = cb;
        this.muxer = new TsMuxer(out);
    }

    private void report(int pct, String text) {
        if (cb != null) cb.onProgress(pct, text);
    }

    public void run() throws Exception {
        CastLog.i(TAG, "=== 开始转码 uri=" + uri + " path=" + path
                + " maxSide=" + maxSide + " bitrate=" + videoBitrate);

        MediaExtractor vEx = openExtractor();
        MediaExtractor aEx = null;
        try {
            int vTrack = pickTrack(vEx, "video/");
            if (vTrack < 0) throw new IOException("没有视频轨");
            vEx.selectTrack(vTrack);
            MediaFormat vFmt = vEx.getTrackFormat(vTrack);
            String vMime = vFmt.getString(MediaFormat.KEY_MIME);
            int srcW = getInt(vFmt, MediaFormat.KEY_WIDTH, 0);
            int srcH = getInt(vFmt, MediaFormat.KEY_HEIGHT, 0);
            long durationUs = getLong(vFmt, MediaFormat.KEY_DURATION, 0);
            CastLog.i(TAG, "视频轨: " + vMime + " " + srcW + "x" + srcH
                    + " 时长=" + (durationUs / 1000) + "ms");

            int aTrack = pickTrack(vEx, "audio/");
            MediaFormat aFmt = null;
            if (aTrack >= 0) {
                aFmt = vEx.getTrackFormat(aTrack);
                CastLog.i(TAG, "音频轨: " + aFmt.getString(MediaFormat.KEY_MIME)
                        + " sr=" + getInt(aFmt, MediaFormat.KEY_SAMPLE_RATE, 0)
                        + " ch=" + getInt(aFmt, MediaFormat.KEY_CHANNEL_COUNT, 0));
            } else {
                CastLog.i(TAG, "没有音频轨，只转视频");
            }

            int[] wh = scale(srcW, srcH, maxSide);
            int outW = wh[0], outH = wh[1];
            int br = videoBitrate > 0 ? videoBitrate : Math.max(1_500_000, outW * outH * 4);
            CastLog.i(TAG, "输出尺寸 " + outW + "x" + outH + " 码率 " + br);

            MediaFormat encFmt = MediaFormat.createVideoFormat("video/avc", outW, outH);
            encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            encFmt.setInteger(MediaFormat.KEY_BIT_RATE, br);
            encFmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

            MediaCodec enc = MediaCodec.createEncoderByType("video/avc");
            enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface encSurface = enc.createInputSurface();
            enc.start();
            CastLog.i(TAG, "视频编码器已启动 " + outW + "x" + outH);

            // 解码输出丢进纹理，再缩放到编码器的尺寸上（尺寸不一致编码器会丢帧）
            GlPipeline gl = new GlPipeline(outW, outH);
            gl.setup(encSurface);
            MediaCodec dec = MediaCodec.createDecoderByType(vMime);
            dec.configure(vFmt, gl.getDecoderSurface(), null, 0);
            dec.start();
            CastLog.i(TAG, "视频解码器已启动 " + srcW + "x" + srcH);

            MediaCodec aDec = null, aEnc = null;
            int sampleRate = 44100, chans = 2;
            if (aTrack >= 0) {
                try {
                    aEx = openExtractor();
                    int at2 = pickTrack(aEx, "audio/");
                    if (at2 >= 0) {
                        aEx.selectTrack(at2);
                        aFmt = aEx.getTrackFormat(at2);
                    }
                    sampleRate = getInt(aFmt, MediaFormat.KEY_SAMPLE_RATE, 44100);
                    chans = getInt(aFmt, MediaFormat.KEY_CHANNEL_COUNT, 2);
                    MediaFormat ae = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, chans);
                    ae.setInteger(MediaFormat.KEY_AAC_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                    ae.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
                    ae.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768);
                    aEnc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                    aEnc.configure(ae, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    aEnc.start();
                    aDec = MediaCodec.createDecoderByType(aFmt.getString(MediaFormat.KEY_MIME));
                    aDec.configure(aFmt, null, null, 0);
                    aDec.start();
                    CastLog.i(TAG, "音频编解码器已启动");
                } catch (Exception e) {
                    CastLog.e(TAG, "音频初始化失败，改为只出视频", e);
                    if (aDec != null) { try { aDec.release(); } catch (Exception ig) {} aDec = null; }
                    if (aEnc != null) { try { aEnc.release(); } catch (Exception ig) {} aEnc = null; }
                    aEx = null;
                }
            }
            pcmFrameBytes = 2 * Math.max(1, chans);
            muxer.setAudioConfig(sampleRate, chans);

            MediaCodec.BufferInfo vi = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
            boolean vInDone = false, vOutDone = false, eosSignaled = false;
            boolean aInDone = aDec == null, aOutDone = aEnc == null;
            int vFrames = 0, aFrames = 0, vDecOut = 0, vEncOut = 0, vEncEmpty = 0, vSamples = 0;
            long t0 = System.currentTimeMillis();
            long lastLog = t0;

            while (!vOutDone) {

                // ---------- 喂视频 ----------
                if (!vInDone) {
                    int idx = dec.dequeueInputBuffer(10000);
                    if (idx >= 0) {
                        ByteBuffer buf = dec.getInputBuffer(idx);
                        int n = buf == null ? -1 : vEx.readSampleData(buf, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            vInDone = true;
                            CastLog.i(TAG, "视频喂完，共 " + vSamples + " 个样本");
                        } else {
                            dec.queueInputBuffer(idx, 0, n, vEx.getSampleTime(), 0);
                            vSamples++;
                            vEx.advance();
                        }
                    }
                }

                // ---------- 解码器出货（画到编码器 Surface）----------
                int di;
                int guard = 0;
                while ((di = dec.dequeueOutputBuffer(vi, 1000)) >= 0) {
                    dec.releaseOutputBuffer(di, true);
                    vDecOut++;
                    try {
                        gl.renderFrame();
                    } catch (Exception e) {
                        if (vDecOut <= 3) CastLog.e(TAG, "GL 画帧失败", e);
                    }
                    if ((vi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        if (!eosSignaled) {
                            try { enc.signalEndOfInputStream(); } catch (Exception ig) {}
                            eosSignaled = true;
                            CastLog.i(TAG, "视频解码到末尾，已通知编码器收尾；解码输出 " + vDecOut + " 帧");
                        }
                        break;
                    }
                    if (guard++ > 200) break;
                }

                // ---------- 编码器出货 ----------
                int ei;
                guard = 0;
                while ((ei = enc.dequeueOutputBuffer(vi, 0)) >= 0) {
                    vEncOut++;
                    boolean eos = (vi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (vi.size > 0) {
                        ByteBuffer eb = enc.getOutputBuffer(ei);
                        if (eb == null) {
                            vEncEmpty++;
                        } else {
                            byte[] d = new byte[vi.size];
                            eb.position(vi.offset);
                            eb.limit(vi.offset + vi.size);
                            eb.get(d);
                            if ((vi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                spsPps = toAnnexB(d);
                                CastLog.i(TAG, "拿到 SPS/PPS " + d.length + " 字节");
                            } else {
                                boolean key = (vi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                                if (videoBaseUs < 0) videoBaseUs = vi.presentationTimeUs;
                                long rel = vi.presentationTimeUs - videoBaseUs;
                                if (rel < 0) rel = 0;
                                byte[] body = toAnnexB(d);
                                if (key && !sentConfig && spsPps != null) {
                                    body = concat(spsPps, body);
                                    sentConfig = true;
                                }
                                muxer.writeVideo(body, rel, rel, key);
                                lastVideoUs = rel;
                                vFrames++;
                                if (vFrames == 1) {
                                    CastLog.i(TAG, "第一帧视频已送出 " + vi.size + " 字节 key=" + key);
                                }
                                flushAudio(lastVideoUs + 300_000);
                            }
                        }
                    }
                    enc.releaseOutputBuffer(ei, false);
                    if (eos) {
                        vOutDone = true;
                        break;
                    }
                    if (guard++ > 200) break;
                }

                // ---------- 音频 ----------
                if (aDec != null && !aInDone) {
                    int idx = aDec.dequeueInputBuffer(0);
                    if (idx >= 0) {
                        ByteBuffer buf = aDec.getInputBuffer(idx);
                        int n = buf == null ? -1 : aEx.readSampleData(buf, 0);
                        if (n < 0) {
                            aDec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            aInDone = true;
                        } else {
                            aDec.queueInputBuffer(idx, 0, n, aEx.getSampleTime(), 0);
                            aEx.advance();
                        }
                    }
                }
                if (aDec != null) {
                    int ai2;
                    int g2 = 0;
                    while ((ai2 = aDec.dequeueOutputBuffer(ai, 0)) >= 0) {
                        if (ai.size > 0) {
                            ByteBuffer ab = aDec.getOutputBuffer(ai2);
                            if (ab != null) {
                                ab.position(ai.offset);
                                ab.limit(ai.offset + ai.size);
                                byte[] tmp = new byte[ai.size];
                                ab.get(tmp);
                                if (pcm.size() == 0) pcmPtsUs = ai.presentationTimeUs;
                                pcm.write(tmp, 0, tmp.length);
                            }
                        }
                        aDec.releaseOutputBuffer(ai2, false);
                        if ((ai.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            aInDone = true;
                            audioEos = true;
                        }
                        if (g2++ > 200) break;
                    }
                }
                if (aEnc != null) {
                    int g3 = 0;
                    while (pcm.size() >= 4096 && g3++ < 8) {
                        int idx = aEnc.dequeueInputBuffer(0);
                        if (idx < 0) break;
                        ByteBuffer pb = aEnc.getInputBuffer(idx);
                        byte[] all = pcm.toByteArray();
                        int take = Math.min(pb == null ? 0 : pb.capacity(), all.length);
                        take -= take % Math.max(1, pcmFrameBytes);
                        if (take <= 0) break;
                        pb.clear();
                        pb.put(all, 0, take);
                        aEnc.queueInputBuffer(idx, 0, take, pcmPtsUs, 0);
                        pcmPtsUs += take * 1_000_000L / (sampleRate * pcmFrameBytes);
                        pcm.reset();
                        if (take < all.length) pcm.write(all, take, all.length - take);
                    }
                    if (audioEos && !audioEosSent && pcm.size() < 4096) {
                        int idx = aEnc.dequeueInputBuffer(0);
                        if (idx >= 0) {
                            aEnc.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            audioEosSent = true;
                        }
                    }
                    int ei2;
                    int g4 = 0;
                    while ((ei2 = aEnc.dequeueOutputBuffer(ai, 0)) >= 0) {
                        if (ai.size > 0 && (ai.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer eb = aEnc.getOutputBuffer(ei2);
                            if (eb != null) {
                                byte[] d = new byte[ai.size];
                                eb.position(ai.offset);
                                eb.limit(ai.offset + ai.size);
                                eb.get(d);
                                if (audioBaseUs < 0) audioBaseUs = ai.presentationTimeUs;
                                long rel = ai.presentationTimeUs - audioBaseUs + audioOffsetUs;
                                if (rel < 0) rel = 0;
                                pendPts.add(new long[]{rel});
                                pendData.add(d);
                                aFrames++;
                                flushAudio(lastVideoUs + 300_000);
                            }
                        }
                        aEnc.releaseOutputBuffer(ei2, false);
                        if (g4++ > 200) break;
                    }
                }

                if (durationUs > 0 && vFrames % 15 == 0 && vFrames > 0) {
                    int pct = (int) Math.min(99, lastVideoUs * 100 / durationUs);
                    report(pct, "转码中 " + pct + "%");
                }
                if (System.currentTimeMillis() - lastLog > 3000) {
                    lastLog = System.currentTimeMillis();
                    CastLog.i(TAG, "进度 样本=" + vSamples + " 解码出=" + vDecOut
                            + " 编码回调=" + vEncOut + " 写入=" + vFrames
                            + " 空buffer=" + vEncEmpty + " 音频=" + aFrames);
                }
                if (System.currentTimeMillis() - t0 > 30 * 60 * 1000L) {
                    CastLog.e(TAG, "超过 30 分钟还没转完，放弃");
                    break;
                }
            }

            flushAudio(Long.MAX_VALUE);
            muxer.flush();

            if (vFrames == 0) {
                CastLog.e(TAG, "视频一帧都没写出去！样本=" + vSamples + " 解码出=" + vDecOut
                        + " 编码回调=" + vEncOut + " 空buffer=" + vEncEmpty);
            }
            CastLog.i(TAG, "转码结束 视频帧=" + vFrames + " 音频帧=" + aFrames
                    + " 耗时=" + (System.currentTimeMillis() - t0) + "ms"
                    + " 最后PTS=" + lastVideoUs);

            safeStop(dec); safeStop(enc); safeStop(aDec); safeStop(aEnc);
            try { gl.release(); } catch (Exception ig) {}
            try { encSurface.release(); } catch (Exception ig) {}
        } finally {
            try { vEx.release(); } catch (Exception ig) {}
            if (aEx != null) { try { aEx.release(); } catch (Exception ig) {} }
        }
    }

    private MediaExtractor openExtractor() throws IOException {
        MediaExtractor ex = new MediaExtractor();
        if (uri != null) ex.setDataSource(ctx, uri, null);
        else ex.setDataSource(path);
        return ex;
    }

    private static int pickTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith(prefix)) return i;
        }
        return -1;
    }

    private void flushAudio(long upTo) throws IOException {
        int i = 0;
        while (i < pendPts.size()) {
            if (pendPts.get(i)[0] > upTo) break;
            muxer.writeAudio(pendData.get(i), pendPts.get(i)[0]);
            i++;
        }
        for (int k = 0; k < i; k++) {
            pendPts.remove(0);
            pendData.remove(0);
        }
    }

    private static int getInt(MediaFormat f, String key, int def) {
        try { return f.getInteger(key); } catch (Exception e) { return def; }
    }

    private static long getLong(MediaFormat f, String key, long def) {
        try { return f.getLong(key); } catch (Exception e) { return def; }
    }

    private static void safeStop(MediaCodec c) {
        if (c == null) return;
        try { c.stop(); } catch (Exception ig) {}
        try { c.release(); } catch (Exception ig) {}
    }

    private static int[] scale(int w, int h, int maxSide) {
        int longSide = Math.max(w, h);
        double f = longSide > maxSide ? (double) maxSide / longSide : 1.0;
        int ow = (int) Math.round(w * f) & ~1;
        int oh = (int) Math.round(h * f) & ~1;
        if (ow < 16) ow = 16;
        if (oh < 16) oh = 16;
        return new int[]{ow, oh};
    }

    private static byte[] toAnnexB(byte[] d) {
        if (d.length < 4) return d;
        boolean annexb = (d[0] == 0 && d[1] == 0 && (d[2] == 1 || (d[2] == 0 && d[3] == 1)));
        if (annexb) return d;
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length + 16);
        int p = 0;
        while (p + 4 <= d.length) {
            int len = ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16)
                    | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
            p += 4;
            if (len <= 0 || p + len > d.length) break;
            o.write(0); o.write(0); o.write(0); o.write(1);
            o.write(d, p, len);
            p += len;
        }
        return o.toByteArray();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
