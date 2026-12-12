package com.walter.videodownloader;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

// Joins a picture-only MP4 and a sound-only MP4 into one file with
// both tracks. YouTube now offers them separately; without this the
// download lands silent.
public class Mux {

    public static File mux(File video, File audio, File out) throws Exception {
        MediaExtractor vex = new MediaExtractor();
        vex.setDataSource(video.getAbsolutePath());
        MediaExtractor aex = new MediaExtractor();
        aex.setDataSource(audio.getAbsolutePath());
        int vTrack = -1, aTrack = -1;
        MediaFormat vFmt = null, aFmt = null;
        for (int i = 0; i < vex.getTrackCount(); i++) {
            MediaFormat f = vex.getTrackFormat(i);
            if (f.getString(MediaFormat.KEY_MIME).startsWith("video/")) { vTrack = i; vFmt = f; break; }
        }
        for (int i = 0; i < aex.getTrackCount(); i++) {
            MediaFormat f = aex.getTrackFormat(i);
            if (f.getString(MediaFormat.KEY_MIME).startsWith("audio/")) { aTrack = i; aFmt = f; break; }
        }
        if (vTrack < 0 || aTrack < 0) throw new Exception("mux: track missing");
        vex.selectTrack(vTrack);
        aex.selectTrack(aTrack);
        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int vOut = muxer.addTrack(vFmt);
        int aOut = muxer.addTrack(aFmt);
        muxer.start();
        copy(vex, muxer, vOut);
        copy(aex, muxer, aOut);
        muxer.stop();
        muxer.release();
        vex.release();
        aex.release();
        return out;
    }

    private static void copy(MediaExtractor ex, MediaMuxer muxer, int outTrack) {
        ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            info.offset = 0;
            info.size = ex.readSampleData(buf, 0);
            if (info.size < 0) break;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            muxer.writeSampleData(outTrack, buf, info);
            ex.advance();
        }
    }
}
