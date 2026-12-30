/*
 * Copyright (c) 2020 LG Electronics Inc.
 * SPDX-License-Identifier: LicenseRef-LGE-Proprietary
 */
package com.connectsdk.service.webos.lgcast.common.streaming;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import com.connectsdk.service.webos.lgcast.common.transfer.RTPStreamer;
import com.connectsdk.service.webos.lgcast.common.transfer.RTPStreamerConfig;
import com.connectsdk.service.webos.lgcast.common.transfer.RTPStreamerData;
import com.connectsdk.service.webos.lgcast.common.utils.Logger;
import com.connectsdk.service.webos.lgcast.common.utils.ThreadUtil;
import com.connectsdk.service.webos.lgcast.screenmirroring.service.MirroringService;
import com.lge.lib.lgcast.iface.MediaData;
import java.util.concurrent.CountDownLatch;

public class RTPStreaming {
    private RTPStreamerConfig.VideoConfig mVideoConfig;
    private RTPStreamerConfig.AudioConfig mAudioConfig;
    private RTPStreamerConfig.SecurityConfig mSecurityConfig;
    private RTPStreamer mRTPStreamer;
    private RtpPacer mPacer;

    private Handler mVideoHandler;
    private Handler mAudioHandler;

    public void setStreamingConfig(RTPStreamerConfig.VideoConfig videoConfig, RTPStreamerConfig.AudioConfig audioConfig, RTPStreamerConfig.SecurityConfig securityConfig) {
        mVideoConfig = videoConfig;
        mAudioConfig = audioConfig;
        mSecurityConfig = securityConfig;
    }

    public void open(Context context, long ssrc, String ip, int videoPort, int audioPort) throws Exception {
        Logger.print("open (ssrc=%d, ip=%s, videoPort=%d, audioPort=%d)", ssrc, ip, videoPort, audioPort);
        if (mVideoConfig == null || mSecurityConfig == null) throw new Exception("Invalid configuration");
        if (context == null) throw new Exception("Invalid arguments");
        boolean hasAudio = mAudioConfig != null;

        mRTPStreamer = RTPStreamer.getInstance();
        mRTPStreamer.initialize(context);
        mRTPStreamer.setStreamMode(RTPStreamerData.ProtocolType.RTP, hasAudio ? RTPStreamerData.MediaType.AV : RTPStreamerData.MediaType.VIDEO, ssrc);
        mRTPStreamer.setVideoConfig(mVideoConfig);

        // LGPower fork: native udpsink emits a whole access unit as one unpaced burst. Insert a
        // loopback token-bucket pacer so large keyframes do not overrun the TV/Wi-Fi receive
        // buffers; appcasting has no retransmission, so every burst loss is a full-frame decoder
        // error ~200 ms later. Audio is forwarded immediately and packets are unmodified.
        String dstIp = ip;
        int videoDstPort = videoPort;
        int audioDstPort = audioPort;
        mPacer = new RtpPacer(
                ip,
                videoPort,
                audioPort,
                mVideoConfig != null ? mVideoConfig.getBitrate() : 6_000_000,
                hasAudio,
                message -> Logger.print("RTP %s", message));
        if (mPacer.start()) {
            dstIp = "127.0.0.1";
            videoDstPort = mPacer.getVideoLocalPort();
            audioDstPort = mPacer.getAudioLocalPort();
        } else {
            Logger.error("RTP pacer unavailable; sending unpaced directly to %s", ip);
            mPacer = null;
        }
        mRTPStreamer.setVideoDstToUri(dstIp, videoDstPort);
        if (hasAudio) {
            mRTPStreamer.setAudioConfig(mAudioConfig);
            mRTPStreamer.setAudioDstToUri(dstIp, audioDstPort);
        }
        mRTPStreamer.setSecurityConfig(mSecurityConfig);
        try {
            mRTPStreamer.start();
        } catch (Exception e) {
            if (mPacer != null) {
                mPacer.close();
                mPacer = null;
            }
            throw e;
        }

        CountDownLatch counter = new CountDownLatch(hasAudio ? 2 : 1);
        ThreadUtil.runInBackground(() -> executeVideoCast(counter));
        if (hasAudio) ThreadUtil.runInBackground(() -> executeAudioCast(counter));
        counter.await();
    }

    public void close() {
        Logger.print("close");
        if (mPacer != null) {
            mPacer.close();
            mPacer = null;
        }
        if (mRTPStreamer != null) mRTPStreamer.stop();
        if (mRTPStreamer != null) mRTPStreamer.terminate();
        mRTPStreamer = null;

        if (mVideoHandler != null) mVideoHandler.getLooper().quit();
        mVideoHandler = null;

        if (mAudioHandler != null) mAudioHandler.getLooper().quit();
        mAudioHandler = null;
    }

    public Handler getVideoStreamHandler() {
        return mVideoHandler;
    }

    public Handler getAudioStreamHandler() {
        return mAudioHandler;
    }

    public void updateMasterKey() {
        if (mRTPStreamer != null) mRTPStreamer.updateMasterKey();
    }

    private void executeVideoCast(CountDownLatch counter) {
        Logger.print("executeVideoCast");
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);

        Looper.prepare();
        mVideoHandler = new Handler(Looper.myLooper()) {
            @Override
            public void handleMessage(Message msg) {
                MediaData mediaData = (MediaData) msg.obj;
                if (mediaData != null) {
                    // Round-6 TV capture showed the native payloader treats this argument as
                    // nanoseconds. LGPower's external encoder supplies milliseconds; LG's stock
                    // VideoCaptureIF supplies 90 kHz PES ticks and keeps its legacy x90 path.
                    long ptsNanos = RtpPacer.videoTimestampNanos(
                            mediaData.pts, MirroringService.isExternalVideo());
                    mRTPStreamer.sendData(RTPStreamerData.MediaType.VIDEO, ptsNanos, mediaData.data);
                }
            }
        };

        counter.countDown();
        Logger.debug("countDown done");

        Looper.loop();
        Logger.print("executeVideoCast done");
    }

    private void executeAudioCast(CountDownLatch counter) {
        Logger.print("executeAudioCast");
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);

        Looper.prepare();
        mAudioHandler = new Handler(Looper.myLooper()) {
            @Override
            public void handleMessage(Message msg) {
                MediaData mediaData = (MediaData) msg.obj;
                if (mediaData != null) mRTPStreamer.sendData(RTPStreamerData.MediaType.AUDIO, 0, mediaData.data);
            }
        };

        counter.countDown();
        Logger.debug("countDown done");

        Looper.loop();
        Logger.print("executeAudioCast done");
    }
}
