package com.connectsdk.service.webos.lgcast.screenmirroring.service;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import com.connectsdk.service.webos.lgcast.common.utils.Logger;
import com.lge.lib.lgcast.iface.MediaData;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

public class AudioOnlyCapture {
    private static final String TAG = "AUDONLY";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int BITRATE = 128000;

    public static volatile int captureMs = 10;
    public static volatile int targetMs = 60;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Handler handler;
    private AudioRecord record;
    private MediaCodec encoder;
    private Thread captureThread;
    private Thread senderThread;
    private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();
    private volatile long readBytes = 0;
    private volatile long sentFrames = 0;
    private volatile long droppedFrames = 0;
    private volatile long droppedByQueue = 0;

    public void startCapture(int sampleRate, int channels, MediaProjection projection, Handler audioHandler) {
        this.handler = audioHandler;
        final int capMs = captureMs;
        final int tgtMs = targetMs;
        int bytesPerSec = sampleRate * channels * 2;
        int captureBytes = Math.max(bytesPerSec * capMs / 1000, 2048);
        int minBuf = AudioRecord.getMinBufferSize(sampleRate, channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf > 0) captureBytes = Math.max(captureBytes, minBuf);
        int readChunk = sampleRate * channels / 1000 * 10; // 10ms slice
        int targetFrames = Math.max(1, tgtMs * SAMPLE_RATE / 1024 / 1000);
        Log.d(TAG, "start cap=" + capMs + "ms buf=" + captureBytes + "B min=" + minBuf + "B target=" + tgtMs + "ms frames=" + targetFrames + " sr=" + sampleRate + " ch=" + channels);
        Logger.print("AudioOnlyCapture start cap=%dms buf=%d target=%dms", capMs, captureBytes, tgtMs);

        AudioPlaybackCaptureConfiguration.Builder cb = new AudioPlaybackCaptureConfiguration.Builder(projection);
        cb.addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA);
        cb.addMatchingUsage(android.media.AudioAttributes.USAGE_GAME);
        cb.addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN);
        AudioPlaybackCaptureConfiguration config = cb.build();

        try {
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
        } catch (Exception e) {
            Log.e(TAG, "encoder failed: " + e);
            return;
        }

        record = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(captureBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build();
        running.set(true);
        record.startRecording();
        Log.d(TAG, "recording buffer=" + captureBytes + " state=" + record.getState());

        senderThread = new Thread(() -> {
            while (running.get()) {
                byte[] frame = queue.poll();
                if (frame == null) {
                    try { Thread.sleep(5); } catch (InterruptedException ignored) {}
                    continue;
                }
                int sz = queue.size();
                if (sz > targetFrames) {
                    int drop = sz - targetFrames;
                    for (int i = 0; i < drop && queue.poll() != null; i++) droppedByQueue++;
                    Log.d(TAG, "drop backlog sz=" + sz + " keep=" + targetFrames);
                }
                Message msg = Message.obtain();
                msg.obj = new MediaData(0, frame);
                if (handler != null && running.get()) {
                    handler.sendMessage(msg);
                    sentFrames++;
                }
            }
        }, "audioonly-sender");
        senderThread.start();

        captureThread = new Thread(() -> {
            byte[] pcm = new byte[readChunk * 2];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastLog = System.currentTimeMillis();
            while (running.get()) {
                int read = record.read(pcm, 0, pcm.length);
                if (read <= 0) continue;
                readBytes += read;
                try {
                    int in = encoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer b = encoder.getInputBuffer(in);
                        if (b != null) {
                            b.clear();
                            b.put(pcm, 0, read);
                            encoder.queueInputBuffer(in, 0, read, 0, 0);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "queue failed: " + e);
                }
                while (true) {
                    int out;
                    try {
                        out = encoder.dequeueOutputBuffer(info, 0);
                    } catch (Exception e) {
                        break;
                    }
                    if (out < 0) break;
                    ByteBuffer ob = encoder.getOutputBuffer(out);
                    if (ob != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(data, 0, info.size);
                        queue.offer(data);
                    }
                    encoder.releaseOutputBuffer(out, false);
                }
                long now = System.currentTimeMillis();
                if (now - lastLog > 3000) {
                    Log.d(TAG, "read=" + readBytes + "B sent=" + sentFrames + " dropped=" + droppedByQueue + " queue=" + queue.size() + " cap=" + capMs + "ms tgt=" + tgtMs + "ms");
                    lastLog = now;
                }
            }
        }, "audioonly-capture");
        captureThread.start();
    }

    public void stopCapture() {
        running.set(false);
        if (captureThread != null) captureThread.interrupt();
        if (senderThread != null) senderThread.interrupt();
        try { if (record != null) { record.stop(); record.release(); } } catch (Exception ignored) {}
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
        queue.clear();
        Log.d(TAG, "stop read=" + readBytes + "B sent=" + sentFrames + " dropped=" + droppedByQueue);
    }
}
