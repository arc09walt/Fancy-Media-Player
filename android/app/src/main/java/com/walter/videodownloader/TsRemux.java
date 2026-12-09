package com.walter.videodownloader;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * A .ts file in, the same show in .mp4 clothing out. Pure
 * repackaging - the phone's own media engine walks the stream
 * and copies every sample into an MP4 box without decoding
 * anything, so it is fast and loses nothing. Streams whose
 * insides are not MP4-shaped (the video is not AVC/HEVC, the
 * sound is not AAC) are refused with the reason, and the caller
 * keeps the .ts.
 */
public final class TsRemux {

    private TsRemux() {}

    public static boolean isTs(String name) {
        return name.toLowerCase().endsWith(".ts");
    }

    public static File remux(File in) throws Exception {
        String name = in.getName();
        File out = new File(in.getParentFile(),
            name.substring(0, name.length() - 3) + ".mp4");
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(in.getAbsolutePath());
        MediaMuxer muxer = null;
        try {
            int tracks = ex.getTrackCount();
            int[] outTrack = new int[tracks];
            long[] firstPts = new long[tracks];
            java.util.Arrays.fill(outTrack, -1);
            java.util.Arrays.fill(firstPts, -1);
            muxer = new MediaMuxer(out.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            for (int i = 0; i < tracks; i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                boolean okVideo = mime.equals("video/avc")
                    || mime.equals("video/hevc") || mime.equals("video/mp4v-es");
                boolean okAudio = mime.equals("audio/mp4a-latm");
                if (!okVideo && !okAudio) {
                    throw new Exception("This stream's insides (" + mime
                        + ") are not MP4-shaped - keeping the .ts.");
                }
                outTrack[i] = muxer.addTrack(f);
            }
            boolean any = false;
            for (int t : outTrack) if (t >= 0) any = true;
            if (!any) throw new Exception("No playable tracks in " + name);
            muxer.start();
            int maxSize = 1024 * 1024;
            for (int i = 0; i < tracks; i++) {
                if (outTrack[i] < 0) continue;
                MediaFormat f = ex.getTrackFormat(i);
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxSize = Math.max(maxSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
            }
            ByteBuffer buf = ByteBuffer.allocate(maxSize);
            // One extractor per track pass keeps sample times honest:
            // the muxer wants each track's clock rebased to zero.
            for (int i = 0; i < tracks; i++) {
                if (outTrack[i] < 0) continue;
                MediaExtractor one = new MediaExtractor();
                one.setDataSource(in.getAbsolutePath());
                one.selectTrack(i);
                MediaCodecBufferShim shim = new MediaCodecBufferShim();
                long lastPts = -1;
                while (true) {
                    int sz = one.readSampleData(buf, 0);
                    if (sz < 0) break;
                    long pts = one.getSampleTime();
                    if (firstPts[i] < 0) firstPts[i] = pts;
                    long rel = pts - firstPts[i];
                    if (rel < 0) rel = 0;
                    if (rel <= lastPts && lastPts >= 0) rel = lastPts + 1;
                    lastPts = rel;
                    shim.set(sz, rel,
                        (one.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    muxer.writeSampleData(outTrack[i], buf, shim.info);
                    one.advance();
                }
                one.release();
            }
        } finally {
            ex.release();
            if (muxer != null) {
                try { muxer.stop(); } catch (Exception ignored) {}
                try { muxer.release(); } catch (Exception ignored) {}
            }
        }
        if (out.length() == 0) {
            out.delete();
            throw new Exception("The MP4 came out empty for " + name);
        }
        return out;
    }

    /** MediaMuxer wants a MediaCodec.BufferInfo; this shim just
     *  fills one in per sample. */
    private static final class MediaCodecBufferShim {
        final android.media.MediaCodec.BufferInfo info =
            new android.media.MediaCodec.BufferInfo();
        void set(int size, long ptsUs, int flags) {
            info.set(0, size, ptsUs, flags);
        }
    }
}
