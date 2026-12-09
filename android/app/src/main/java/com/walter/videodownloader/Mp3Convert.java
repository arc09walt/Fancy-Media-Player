package com.walter.videodownloader;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import de.sciss.jump3r.lowlevel.LameEncoder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

import javax.sound.sampled.AudioFormat;

/**
 * Video file in, MP3 out. The phone's own media engine decodes the
 * audio track to PCM; a pure-Java LAME port (Jump3r) encodes the MP3,
 * so this works fully offline with no ffmpeg on the phone.
 */
public final class Mp3Convert {

    private Mp3Convert() {}

    public static File convert(File in, Engine.Progress progress) throws Exception {
        String name = in.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        File out = new File(in.getParentFile(), base + ".mp3");

        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(in.getAbsolutePath());
        int track = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
        }
        if (track < 0 || fmt == null) {
            ex.release();
            throw new Exception("No audio track in " + name);
        }
        ex.selectTrack(track);
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        int sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        long durationUs = fmt.containsKey(MediaFormat.KEY_DURATION)
            ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;

        AudioFormat pcmFmt = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
            sampleRate, 16, channels, channels * 2, sampleRate, false);
        LameEncoder enc = new LameEncoder(pcmFmt, 192,
            LameEncoder.CHANNEL_MODE_AUTO, LameEncoder.QUALITY_MIDDLE, false);
        byte[] mp3Buf = new byte[enc.getMP3BufferSize()];
        int pcmBufSize = enc.getPCMBufferSize();

        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        codec.configure(fmt, null, null, 0);
        codec.start();

        FileOutputStream fos = new FileOutputStream(out);
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            byte[] pending = new byte[0];
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(outIdx);
                    int avail = info.size;
                    byte[] chunk = new byte[pending.length + avail];
                    System.arraycopy(pending, 0, chunk, 0, pending.length);
                    ob.position(info.offset);
                    ob.limit(info.offset + avail);
                    ob.get(chunk, pending.length, avail);
                    codec.releaseOutputBuffer(outIdx, false);
                    int off = 0;
                    while (chunk.length - off >= pcmBufSize) {
                        int w = enc.encodeBuffer(chunk, off, pcmBufSize, mp3Buf);
                        if (w > 0) fos.write(mp3Buf, 0, w);
                        off += pcmBufSize;
                    }
                    pending = new byte[chunk.length - off];
                    System.arraycopy(chunk, off, pending, 0, pending.length);
                    if (durationUs > 0 && progress != null) {
                        int pct = (int) (info.presentationTimeUs * 100 / durationUs);
                        progress.onStatus("Converting to MP3 " + pct + "%", pct);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                }
            }
            if (pending.length > 0) {
                int w = enc.encodeBuffer(pending, 0, pending.length, mp3Buf);
                if (w > 0) fos.write(mp3Buf, 0, w);
            }
            int w = enc.encodeFinish(mp3Buf);
            if (w > 0) fos.write(mp3Buf, 0, w);
        } finally {
            fos.close();
            try { codec.stop(); } catch (Exception ignored) {}
            codec.release();
            ex.release();
            enc.close();
        }
        if (out.length() == 0) {
            out.delete();
            throw new Exception("MP3 came out empty for " + name);
        }
        return out;
    }
}
