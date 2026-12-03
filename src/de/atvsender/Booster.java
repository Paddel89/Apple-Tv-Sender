package de.atvsender;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/** Makes the audio of a video/music file louder: decodes the audio track, applies gain with a
 *  soft limiter (no harsh clipping), re-encodes AAC and muxes it with the untouched video track. */
public final class Booster {
    public interface Progress { void update(int percent); boolean cancelled(); }

    public static final class Result { public File file; public String type; public double peakBefore; public float gain; }

    private Booster() {}

    /** Soft limiter: linear up to the knee, then smoothly approaches full scale. */
    private static float limit(float x) {
        float a = Math.abs(x), knee = 0.8f;
        if (a <= knee) return x;
        float y = knee + (1 - knee) * (float) Math.tanh((a - knee) / (1 - knee));
        return x < 0 ? -y : y;
    }

    /** Decodes the audio once to find its loudest sample (0..1); -1 if there is no audio track. */
    public static double scanPeak(Context ctx, Uri uri, Progress p) throws IOException { double[] r = scan(ctx, uri, p); return r == null ? -1 : r[0]; }

    /** Returns {peak, loudness} (0..1) where loudness is the 95th percentile of 50 ms RMS windows; null without audio. */
    public static double[] scan(Context ctx, Uri uri, Progress p) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(ctx, uri, null);
        int audio = -1;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("audio/")) { audio = i; break; }
        }
        if (audio < 0) { ex.release(); return null; }
        MediaFormat af = ex.getTrackFormat(audio);
        long durUs = af.containsKey(MediaFormat.KEY_DURATION) ? af.getLong(MediaFormat.KEY_DURATION) : 0;
        int win = Math.max(256, (int) (af.getInteger(MediaFormat.KEY_SAMPLE_RATE) * af.getInteger(MediaFormat.KEY_CHANNEL_COUNT) * 0.05));
        List<Float> rms = new ArrayList<>();
        double acc = 0; int cnt = 0;
        ex.selectTrack(audio);
        MediaCodec dec = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
        dec.configure(af, null, null, 0);
        dec.start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inDone = false;
        int peak = 0, lastPct = -1;
        try {
            while (true) {
                if (p != null && p.cancelled()) throw new IOException("abgebrochen");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        int n = ex.readSampleData(dec.getInputBuffer(ii), 0);
                        if (n < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else {
                            long t = ex.getSampleTime();
                            dec.queueInputBuffer(ii, 0, n, t, 0); ex.advance();
                            if (durUs > 0 && p != null) { int pct = (int) Math.min(99, t * 100 / durUs); if (pct != lastPct) { lastPct = pct; p.update(pct); } }
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(bi, 5000);
                if (oi >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    ob.position(bi.offset); ob.limit(bi.offset + bi.size);
                    ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                    for (int i = 0, ns = bi.size / 2; i < ns; i++) {
                        int v = sb.get(i); int a = Math.abs(v); if (a > peak) peak = a;
                        double f = v / 32768.0; acc += f * f;
                        if (++cnt == win) { rms.add((float) Math.sqrt(acc / cnt)); acc = 0; cnt = 0; }
                    }
                    boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    dec.releaseOutputBuffer(oi, false);
                    if (eos) break;
                }
            }
        } finally { try { dec.stop(); } catch (Exception ignored) { } dec.release(); ex.release(); }
        if (cnt > win / 4) rms.add((float) Math.sqrt(acc / cnt));
        double loud = 0;
        if (!rms.isEmpty()) { java.util.Collections.sort(rms); loud = rms.get(Math.min(rms.size() - 1, (int) (rms.size() * 0.95))); }
        return new double[]{peak / 32768.0, loud};
    }

    public static Result boost(Context ctx, Uri uri, float gain, Progress p) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(ctx, uri, null);
        int audio = -1, video = -1;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m == null) continue;
            if (audio < 0 && m.startsWith("audio/")) audio = i;
            else if (video < 0 && m.startsWith("video/")) video = i;
        }
        if (audio < 0) { ex.release(); return null; }
        MediaFormat af = ex.getTrackFormat(audio);
        long durUs = af.containsKey(MediaFormat.KEY_DURATION) ? af.getLong(MediaFormat.KEY_DURATION) : 0;

        // ---- pass 1: decode -> gain -> encode audio into a temp file ----
        File tmp = new File(ctx.getCacheDir(), "boost_audio.bin");
        RandomAccessFile raf = new RandomAccessFile(tmp, "rw");
        raf.setLength(0);
        List<long[]> idx = new ArrayList<>(); // offset, size, ptsUs, flags
        MediaFormat encOut = null;
        double peak = 0;
        ex.selectTrack(audio);
        MediaCodec dec = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
        dec.configure(af, null, null, 0);
        dec.start();
        MediaCodec enc = null;
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo(), ei = new MediaCodec.BufferInfo();
        boolean inDone = false, decDone = false, encDone = false;
        int rate = af.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = af.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        long samplesOut = 0;
        byte[] chunk = new byte[0];
        int lastPct = -1;
        boolean[] encEos = {false};
        float env = 0, rel = (float) Math.exp(-1.0 / (0.15 * rate * ch)), ceil = 0.89f;
        try {
            while (!encDone) {
                if (p != null && p.cancelled()) throw new IOException("abgebrochen");
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int n = ex.readSampleData(b, 0);
                        if (n < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else {
                            long t = ex.getSampleTime();
                            dec.queueInputBuffer(ii, 0, n, t, 0);
                            ex.advance();
                            if (durUs > 0 && p != null) { int pct = (int) Math.min(99, t * 100 / durUs); if (pct != lastPct) { lastPct = pct; p.update(pct); } }
                        }
                    }
                }
                if (!decDone) {
                    int oi = dec.dequeueOutputBuffer(bi, 5000);
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = dec.getOutputFormat();
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    } else if (oi >= 0) {
                        if (enc == null) enc = newEncoder(rate, ch);
                        ByteBuffer ob = dec.getOutputBuffer(oi);
                        int n = bi.size;
                        if (chunk.length < n) chunk = new byte[n];
                        ob.position(bi.offset); ob.limit(bi.offset + n);
                        ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                        int ns = n / 2;
                        ByteBuffer outPcm = ByteBuffer.wrap(chunk, 0, n).order(ByteOrder.nativeOrder());
                        for (int i = 0; i < ns; i++) {
                            float s = sb.get(i) / 32768f;
                            peak = Math.max(peak, Math.abs(s));
                            float x = s * gain, a = Math.abs(x);
                            env = a > env ? a : env * rel;           // peak follower: instant attack, 150 ms release
                            float y = env > ceil ? x * (ceil / env) : x; // limiter: turn down only the loud moments
                            outPcm.putShort((short) Math.round(limit(y) * 32767f));
                        }
                        boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        dec.releaseOutputBuffer(oi, false);
                        // feed encoder (may need several input buffers)
                        int off = 0;
                        while (off < n || eos) {
                            int ii = enc.dequeueInputBuffer(5000);
                            if (ii < 0) { encOutput(enc, ei, raf, idx, encEos); continue; }
                            ByteBuffer b = enc.getInputBuffer(ii);
                            int k = Math.min(b.remaining(), n - off);
                            k -= k % (2 * ch);
                            b.put(chunk, off, k);
                            long pts = samplesOut * 1000000L / rate;
                            samplesOut += k / (2 * ch);
                            off += k;
                            boolean last = eos && off >= n;
                            enc.queueInputBuffer(ii, 0, k, pts, last ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                            if (last) break;
                        }
                        if (eos) decDone = true;
                    }
                }
                if (enc != null) {
                    MediaFormat f = encOutput(enc, ei, raf, idx, encEos);
                    if (f != null) encOut = f;
                    if (encEos[0]) encDone = true;
                } else if (decDone) encDone = true;
            }
        } finally {
            try { dec.stop(); } catch (Exception ignored) { } dec.release();
            if (enc != null) { try { enc.stop(); } catch (Exception ignored) { } enc.release(); }
        }
        if (encOut == null) encOut = lastFormat;
        if (encOut == null || idx.isEmpty()) { raf.close(); ex.release(); throw new IOException("Ton konnte nicht neu kodiert werden"); }

        // ---- pass 2: mux video (copied) + new audio, interleaved by time ----
        File[] old = ctx.getCacheDir().listFiles();
        if (old != null) for (File f : old) if (f.getName().startsWith("boosted") && f.lastModified() < System.currentTimeMillis() - 60000) f.delete();
        File outFile = new File(ctx.getCacheDir(), "boosted-" + System.currentTimeMillis() + ".mp4");
        MediaMuxer mux = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int vOut = -1;
        MediaFormat vf = null;
        if (video >= 0) {
            vf = ex.getTrackFormat(video);
            if (vf.containsKey("rotation-degrees")) mux.setOrientationHint(vf.getInteger("rotation-degrees"));
            vOut = mux.addTrack(vf);
        }
        int aOut = mux.addTrack(encOut);
        mux.start();
        ex.unselectTrack(audio);
        int maxIn = 4 * 1024 * 1024;
        if (vf != null && vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxIn = Math.max(vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 256 * 1024);
        ByteBuffer vb = ByteBuffer.allocateDirect(maxIn);
        byte[] abuf = new byte[8192];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean vDone = video < 0;
        if (!vDone) { ex.selectTrack(video); ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); }
        int ai = 0;
        try {
            while (!vDone || ai < idx.size()) {
                long vt = vDone ? Long.MAX_VALUE : ex.getSampleTime();
                if (vt < 0) { vDone = true; continue; }
                long at = ai < idx.size() ? idx.get(ai)[2] : Long.MAX_VALUE;
                if (vt <= at) {
                    vb.clear();
                    int n = ex.readSampleData(vb, 0);
                    if (n < 0) { vDone = true; continue; }
                    info.set(0, n, vt, (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    mux.writeSampleData(vOut, vb, info);
                    ex.advance();
                } else {
                    long[] e = idx.get(ai++);
                    int n = (int) e[1];
                    if (abuf.length < n) abuf = new byte[n];
                    raf.seek(e[0]); raf.readFully(abuf, 0, n);
                    info.set(0, n, e[2], (int) e[3]);
                    mux.writeSampleData(aOut, ByteBuffer.wrap(abuf, 0, n), info);
                }
            }
        } finally {
            try { mux.stop(); } catch (Exception ignored) { }
            mux.release(); ex.release(); raf.close(); tmp.delete();
        }
        if (p != null) p.update(100);
        Result r = new Result();
        r.file = outFile; r.type = video >= 0 ? "video/mp4" : "audio/mp4"; r.peakBefore = peak; r.gain = gain;
        return r;
    }

    private static MediaFormat lastFormat;

    private static MediaCodec newEncoder(int rate, int ch) throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, ch > 1 ? 192000 : 128000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        c.start();
        lastFormat = null;
        return c;
    }

    /** Drains available encoder output into the temp file; returns the output format if it changed. */
    private static MediaFormat encOutput(MediaCodec enc, MediaCodec.BufferInfo ei, RandomAccessFile raf, List<long[]> idx, boolean[] eos) throws IOException {
        MediaFormat changed = null;
        while (true) {
            int oi = enc.dequeueOutputBuffer(ei, 0);
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { changed = enc.getOutputFormat(); lastFormat = changed; continue; }
            if (oi < 0) return changed;
            ByteBuffer b = enc.getOutputBuffer(oi);
            if ((ei.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && ei.size > 0) {
                byte[] d = new byte[ei.size];
                b.position(ei.offset); b.get(d);
                long off = raf.length();
                raf.seek(off); raf.write(d);
                idx.add(new long[]{off, d.length, ei.presentationTimeUs, 0});
            }
            int fl = ei.flags;
            enc.releaseOutputBuffer(oi, false);
            if ((fl & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { eos[0] = true; return changed; }
        }
    }
}
