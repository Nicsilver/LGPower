/*
 * Copyright (c) 2020 LG Electronics Inc.
 * SPDX-License-Identifier: LicenseRef-LGE-Proprietary
 */
package com.connectsdk.service.webos.lgcast.screenmirroring.service;

import android.annotation.SuppressLint;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.connectsdk.R;
import com.connectsdk.device.ConnectableDevice;
import com.connectsdk.discovery.DiscoveryManager;
import com.connectsdk.service.webos.lgcast.common.connection.ConnectionManager;
import com.connectsdk.service.webos.lgcast.common.connection.ConnectionManagerError;
import com.connectsdk.service.webos.lgcast.common.connection.ConnectionManagerListener;
import com.connectsdk.service.webos.lgcast.common.connection.MobileDescription;
import com.connectsdk.service.webos.lgcast.common.streaming.RTPStreaming;
import com.connectsdk.service.webos.lgcast.common.utils.AppUtil;
import com.connectsdk.service.webos.lgcast.common.utils.HandlerThreadEx;
import com.connectsdk.service.webos.lgcast.common.utils.IOUtil;
import com.connectsdk.service.webos.lgcast.common.utils.Logger;
import com.connectsdk.service.webos.lgcast.common.utils.StringUtil;
import com.connectsdk.service.webos.lgcast.common.utils.ThreadUtil;
import com.connectsdk.service.webos.lgcast.common.utils.TimerUtil;
import com.connectsdk.service.webos.lgcast.screenmirroring.ScreenMirroringConfig;
import com.connectsdk.service.webos.lgcast.screenmirroring.ScreenMirroringConst;
import com.connectsdk.service.webos.lgcast.screenmirroring.capability.MirroringSinkCapability;
import com.connectsdk.service.webos.lgcast.screenmirroring.capability.MirroringSourceCapability;
import com.connectsdk.service.webos.lgcast.screenmirroring.capability.VideoSizeInfo;
import com.connectsdk.service.webos.lgcast.screenmirroring.uibc.UibcAccessibilityService;
import com.lge.lib.lgcast.iface.AudioCaptureIF;
import com.lge.lib.lgcast.iface.VideoCaptureIF;
import org.json.JSONObject;

public class MirroringService extends Service {

    // ---- MiraStream fork: inject already-encoded video (caster capture of a secondary display) ----
    private static volatile boolean sExternalVideo = false;
    private static volatile boolean sAudioEnabled = true;
    private static volatile boolean sAudioOnly = false;
    private static volatile Handler sVideoSink = null;
    // LG Cast fork: LGPower's own H.264 surface encoder feeds these frames instead of LG's
    // MediaRecorder/MPEG-TS VideoCaptureIF. One service instance exists at a time.
    private static volatile MirroringService sInstance = null;

    public static void setExternalVideo(boolean enabled) {
        sExternalVideo = enabled;
    }

    public static void setAudioOnly(boolean enabled) {
        sAudioOnly = enabled;
    }

    public static boolean isAudioOnly() {
        return sAudioOnly;
    }

    public static void setAudioBuffers(int capMs, int tgtMs) {
        AudioOnlyCapture.captureMs = capMs;
        AudioOnlyCapture.targetMs = tgtMs;
    }

    public static void setAudioEnabled(boolean enabled) {
        sAudioEnabled = enabled;
    }

    public static boolean isAudioEnabled() {
        return sAudioEnabled;
    }

    public static boolean isExternalVideo() {
        return sExternalVideo;
    }

    public static void setExternalSource(int width, int height, int bitrate) {
        setExternalSource(width, height, bitrate, width, height, null);
    }

    /**
     * LG Cast fork: advertises the geometry of frames that will be injected by
     * {@link #injectVideoFrame}. Must be called before the TV connection is established so the
     * source capability sent to the TV matches the encoder (resolution, active region,
     * orientation, bitrate); call {@link #updateExternalSource} later if the phone rotates.
     */
    public static void setExternalSource(int width, int height, int bitrate,
            int activeWidth, int activeHeight, String orientation) {
        sExternalWidth = width;
        sExternalHeight = height;
        sExternalBitrate = bitrate;
        sExternalActiveWidth = activeWidth;
        sExternalActiveHeight = activeHeight;
        sExternalOrientation = orientation;
    }

    /**
     * LG Cast fork: applies a new external geometry and tells the TV with SET_PARAMETER.
     * Used when the phone display rotates while LGPower's external encoder is streaming.
     */
    public static void updateExternalSource(int width, int height, int bitrate,
            int activeWidth, int activeHeight, String orientation) {
        setExternalSource(width, height, bitrate, activeWidth, activeHeight, orientation);
        MirroringService service = sInstance;
        if (service != null && service.mServiceHandler != null) {
            service.mServiceHandler.post(service::pushExternalCapabilityUpdate);
        } else {
            Logger.error("updateExternalSource: MirroringService is not running");
        }
    }

    /** LG Cast fork: the MediaProjection created for this session, shared with LGPower's encoder. */
    public static MediaProjection getActiveMediaProjection() {
        MirroringService service = sInstance;
        return (service != null) ? service.mMediaProjection : null;
    }

    /** LG Cast fork: true once the external RTP video sink is accepting injected frames. */
    public static boolean isExternalSinkReady() {
        return sVideoSink != null && sStreamStartMs > 0;
    }

    /**
     * LG Cast fork: fallback used when LGPower's external encoder fails after the TV has
     * started the session. Restores LG's stock capability and starts LG's own MediaRecorder
     * VideoCaptureIF on the same RTP sink so LG Cast keeps working.
     */
    public static void fallbackToStockVideoCapture() {
        MirroringService service = sInstance;
        if (service == null || service.mServiceHandler == null) {
            Logger.error("fallbackToStockVideoCapture: MirroringService is not running");
            return;
        }
        service.mServiceHandler.post(service::startStockVideoCaptureFallback);
    }

    /** LG Cast fork: override the RAM-derived video bitrate for the captured phone screen. */
    public static void setVideoBitrate(int bitrate) {
        sVideoBitrateOverride = bitrate;
    }

    private static volatile int sExternalWidth = 0;
    private static volatile int sExternalHeight = 0;
    private static volatile int sExternalBitrate = 0;
    private static volatile int sExternalActiveWidth = 0;
    private static volatile int sExternalActiveHeight = 0;
    private static volatile String sExternalOrientation = null;
    private static volatile int sVideoBitrateOverride = 0;
    private static volatile long sStreamStartMs = 0;
    /** Stock fallback keeps LG's MediaRecorder load reasonable; the external path uses 24 Mbps. */
    private static final int STOCK_FALLBACK_MAX_BITRATE = 16_000_000;

    /** Clock origin shared by the LG audio pipeline and injected external video. */
    public static long getStreamStartMs() {
        return sStreamStartMs;
    }

    /** Feed one Annex-B H.264 access unit into LG's encrypted RTP pipeline. */
    public static void injectVideoFrame(byte[] annexBFrame, long ptsMs) {
        Handler h = sVideoSink;
        if (h == null) {
            if (sMissingSinkLogged == false) {
                sMissingSinkLogged = true;
                Logger.error("injectVideoFrame: video sink not ready, dropping frames");
            }
            return;
        }
        sInjected++;
        android.os.Message m = android.os.Message.obtain();
        m.obj = new com.lge.lib.lgcast.iface.MediaData(ptsMs, annexBFrame);
        h.sendMessage(m);
    }

    private static int sInjected = 0;
    private static boolean sMissingSinkLogged = false;
    private HandlerThreadEx mServiceHandler;

    private MirroringServiceEvent mMirroringServiceEvent;
    private MirroringVolume mMirroringVolume;
    private volatile MediaProjection mMediaProjection;

    private ConnectionManager mConnectionManager;
    private MirroringSinkCapability mMirroringSinkCapability;
    private MirroringSourceCapability mMirroringSourceCapability;

    private RTPStreaming mRTPStreaming;
    private AudioCaptureIF mAudioCapture;
    private AudioOnlyCapture mAudioOnlyCapture;
    private VideoCaptureIF mVideoCapture;

    private int mCurrentOrientation;
    private int mCurrentScreenWidth;

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        Logger.showDebug(com.connectsdk.BuildConfig.DEBUG);
        mServiceHandler = new HandlerThreadEx("MirroringService Handler");
        mServiceHandler.start();

        mCurrentOrientation = AppUtil.getOrientation(this);
        mCurrentScreenWidth = getResources().getConfiguration().smallestScreenWidthDp;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sInstance == this) sInstance = null;
        mServiceHandler.quit();
        mServiceHandler = null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.print("onStartCommand: " + StringUtil.toString(intent));
        String action = (intent != null) ? intent.getAction() : null;
        if (intent == null || intent.getAction() == null) {
            Logger.print("Null intent; prevent zombie restart");
            return START_NOT_STICKY;
        }
        mServiceHandler.post(() -> {
            if (MirroringServiceIF.ACTION_START_REQUEST.equals(action) == true) executeStart(intent);
            else if (MirroringServiceIF.ACTION_STOP_REQUEST.equals(action) == true) executeStop();
            else if (MirroringServiceIF.ACTION_STOP_BY_NOTIFICATION.equals(action) == true) executeStopByNotification();
        });

        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mConnectionManager == null || mMirroringSinkCapability == null || mMirroringSourceCapability == null) return; // Device is not connected
        if (sExternalVideo) {
            // LG Cast fork: LGPower's external encoder owns rotation and pushes its own capability
            // update; the stock path would overwrite it with LG's 30 fps/MediaRecorder geometry.
            mCurrentOrientation = newConfig.orientation;
            mCurrentScreenWidth = newConfig.smallestScreenWidthDp;
            Logger.print("onConfigurationChanged: external video active; rotation handled by LGPower encoder");
            return;
        }

        if (mCurrentOrientation != newConfig.orientation) {
            Logger.debug("Orientation changed: old=%d, new=%d", mCurrentOrientation, newConfig.orientation);
            mCurrentOrientation = newConfig.orientation;
            updateVideoSizeInfo((mCurrentOrientation == Configuration.ORIENTATION_LANDSCAPE) ? ScreenMirroringConst.LANDSCAPE : ScreenMirroringConst.PORTRAIT);
        }

        if (mCurrentScreenWidth != newConfig.smallestScreenWidthDp) {
            Logger.debug("Screen width changed: old=%d, new=%d", mCurrentScreenWidth, newConfig.smallestScreenWidthDp);
            mCurrentScreenWidth = newConfig.smallestScreenWidthDp;
            updateVideoSizeInfo((mCurrentOrientation == Configuration.ORIENTATION_LANDSCAPE) ? ScreenMirroringConst.LANDSCAPE : ScreenMirroringConst.PORTRAIT);
        }
    }

    private void executeStart(Intent intent) {
        ConnectionManagerListener connectionListener = new ConnectionManagerListener() {
            @Override
            public void onPairingRequested() {
                Logger.debug("onPairingRequested");
                MirroringServiceIF.notifyPairing(getBaseContext());
            }

            @Override
            public void onPairingRejected() {
                Logger.error("onPairingRejected");
                // LG Cast fork: announce the rejection before the start response so callers
                // can show a specific "declined the prompt" message.
                MirroringServiceIF.notifyError(getBaseContext(), MirroringServiceError.ERROR_PAIRING_REJECTED);
                MirroringServiceIF.respondStart(getBaseContext(), false, false);
                stop();
            }

            @Override
            public void onConnectionFailed(String message) {
                Logger.error("onConnectionFailed (%s)", message);
                MirroringServiceIF.respondStart(getBaseContext(), false, false);
                stop();
            }

            @Override
            public void onConnectionCompleted(JSONObject jsonObj) {
                Logger.debug("onConnectionCompleted");
                mMirroringSinkCapability = new MirroringSinkCapability(jsonObj);
                mMirroringSinkCapability.displayOrientation = (ScreenMirroringConfig.Test.displayOrientation != null) ? ScreenMirroringConfig.Test.displayOrientation : mMirroringSinkCapability.displayOrientation;
                mMirroringSinkCapability.debug();

                mMirroringSourceCapability = MirroringServiceFunc.createMirroringSourceCapa(getBaseContext(), mMirroringSinkCapability);
                applyExternalVideoCapability();
                mMirroringSourceCapability.debug();

                MobileDescription mobileDescription = new MobileDescription(getBaseContext());
                mobileDescription.debug();

                mConnectionManager.setSourceDeviceCapability(mMirroringSourceCapability.toJSONObject(), mobileDescription.toJSONObject());
                UibcAccessibilityService.onDisplayRotated(mMirroringSinkCapability.displayOrientation); // TODO: Check it later.
            }

            @Override
            public void onReceivePlayCommand(JSONObject jsonObj) {
                Logger.debug("onReceivePlayCommand");
                boolean result = startCaptureAndStreaming(intent);
                MirroringServiceIF.respondStart(getBaseContext(), result, MirroringServiceFunc.isDualScreen(intent));
                if (result == false) stop();
            }

            @Override
            public void onReceiveStopCommand(JSONObject jsonObj) {
                Logger.error("onReceiveStopCommand (noop)");
            }

            @Override
            public void onReceiveGetParameter(JSONObject jsonObj) {
                Logger.error("onReceiveGetParameter (noop)");
            }

            @Override
            public void onReceiveSetParameter(JSONObject jsonObj) {
                Logger.debug("onReceiveSetParameter");
                JSONObject mirroringObj = (jsonObj != null) ? jsonObj.optJSONObject("mirroring") : null;
                String displayOrientation = (mirroringObj != null) ? mirroringObj.optString("displayOrientation") : null;
                if (displayOrientation == null) return;

                Logger.debug("onDisplayRotated (displayOrientation=%s, phoneOrientation=%s)", displayOrientation, AppUtil.getOrientation(getBaseContext()));
                if (sExternalVideo) {
                    // LG Cast fork: frames come from LGPower's own encoder, which follows the phone
                    // display. Acknowledge the TV's request with our actual geometry instead of
                    // letting the stock path rewrite it with LG's 30 fps/MediaRecorder sizing.
                    Logger.print("onReceiveSetParameter: TV displayOrientation=%s while external video is active; confirming LGPower geometry", displayOrientation);
                    pushExternalCapabilityUpdate();
                    return;
                }
                UibcAccessibilityService.onDisplayRotated(displayOrientation); // TODO: Check it!!

                if (mMirroringSinkCapability != null && mMirroringSinkCapability.isSupportPortraitMode() == true) {
                    if (sAudioOnly) return;
                    updateVideoSizeInfo(displayOrientation);
                    if (mVideoCapture != null) mVideoCapture.resizeCapture(mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight, mMirroringSourceCapability.videoBitrate);
                } else {
                    Logger.error("TV does not support PORTRAIT mode");
                }
            }

            @Override
            public void onError(ConnectionManagerError connectionError, String errorMessage) {
                Logger.error("onError: connectionError=%s, errorMessage=%s", connectionError, errorMessage);
                TimerUtil.schedule(() -> MirroringServiceIF.notifyError(getBaseContext(), MirroringServiceIF.toMirroringError(connectionError)), 150);
                stop();
            }
        };

        Logger.print("executeStart");
        start(intent, connectionListener);
        if (com.connectsdk.BuildConfig.DEBUG == true) AppUtil.showToastLong(this, "########## DEBUG version ##########");
    }

    private void executeStop() {
        Logger.print("executeStop");
        stop();
        MirroringServiceIF.respondStop(this, true);
    }

    private void executeStopByNotification() {
        Logger.print("executeStopByNotification");
        stop();
        MirroringServiceIF.notifyError(this, MirroringServiceError.ERROR_STOPPED_BY_NOTIFICATION);
    }

    ///////////////////////////////////////////////////////////////////////////////////////////////

    private void start(Intent intent, ConnectionManagerListener connectionListener) {
        Logger.print("stop");
        initializeService();
        openTvConnection(intent, connectionListener);
    }

    private void stop() {
        Logger.print("stop");
        stopCaptureAndStreaming();
        closeTvConnection();
        terminateService();
    }

    @SuppressLint("NewApi")
    private void initializeService() {
        Logger.print("initializeService (SDK version=%s)", IOUtil.readRawResourceText(this, R.raw.lgcast_version));
        startForeground(ScreenMirroringConfig.Notification.ID, MirroringServiceFunc.createNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        Intent intent = new Intent(this, UibcAccessibilityService.class).setAction(UibcAccessibilityService.START_SERVICE);
        startService(intent);

        //???mUibcAppEventDispatcher = new UibcAppEventDispatcher(getApplication());
        //???mUibcAppEventDispatcher.create();

        mMirroringServiceEvent = new MirroringServiceEvent(this);
        mMirroringServiceEvent.startScreenOnOffReceiver(turnOn -> {
            if (mConnectionManager != null) mConnectionManager.notifyScreenOnOff(turnOn);
        });

        mMirroringServiceEvent.startAccessibilitySettingObserver(uibcEnabled -> {
            JSONObject uibcInfo = MirroringServiceFunc.createUibcInfo(getBaseContext());
            if (mConnectionManager != null) mConnectionManager.updateSourceDeviceCapability(uibcInfo);
        });

        if (sAudioEnabled) {
            mMirroringVolume = new MirroringVolume(this);
            mMirroringVolume.startMute();
        }
    }

    private void terminateService() {
        Logger.print("terminateService");
        if (mMirroringVolume != null) mMirroringVolume.stopMute();
        mMirroringVolume = null;

        if (mMirroringServiceEvent != null) mMirroringServiceEvent.quit();
        mMirroringServiceEvent = null;

        //???if (mUibcAppEventDispatcher != null) mUibcAppEventDispatcher.destroy();
        //???mUibcAppEventDispatcher = null;

        Intent intent = new Intent(this, UibcAccessibilityService.class).setAction(UibcAccessibilityService.STOP_SERVICE);
        startService(intent);

        stopForeground(true);
        ThreadUtil.runOnMainLooper(this::stopSelf, 150);
    }

    private void openTvConnection(Intent intent, ConnectionManagerListener connectionListener) {
        Logger.print("openTvConnection");

        if (ScreenMirroringConfig.Test.usePcPlayer == true) {
            mMirroringSinkCapability = MirroringServiceFunc.createPcMirroringSinkCapa();
            mMirroringSourceCapability = MirroringServiceFunc.createPcMirroringSourceCapa();
            if (connectionListener != null) connectionListener.onReceivePlayCommand(null);
        } else {
            String deviceIpAddress = MirroringServiceFunc.getDeviceIpAddress(intent);
            ConnectableDevice connectableDevice = DiscoveryManager.getInstance().getDeviceByIpAddress(deviceIpAddress);
            mConnectionManager = new ConnectionManager("mirroring");
            mConnectionManager.openConnection(connectableDevice, connectionListener);
        }
    }

    private void closeTvConnection() {
        Logger.print("closeTvConnection");
        if (mConnectionManager != null) mConnectionManager.closeConnection();
        mConnectionManager = null;
    }

    private boolean startCaptureAndStreaming(Intent intent) {
        Logger.print("startCaptureAndStreaming");
        sStreamStartMs = SystemClock.elapsedRealtime();

        try {
            mMediaProjection = MirroringServiceFunc.getMediaProjection(this, intent);
            // LG Cast fork: both the external encoder and the stock capture need the projection.
            if (mMediaProjection == null) throw new Exception("Invalid projection");
            if (mMediaProjection != null) mMediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    super.onStop();
                    Logger.print("stop");
                    if (mServiceHandler != null) {
                        mServiceHandler.post(() -> executeStopByNotification(), 300);
                    }
                }
            }, null);

            applyExternalVideoCapability();

            if (sAudioOnly) {
                Logger.print("audio-only mode, tiny video keepalive for TV decoder");
                mMirroringSourceCapability.videoWidth = 320;
                mMirroringSourceCapability.videoHeight = 180;
                mMirroringSourceCapability.videoBitrate = 512 * 1024;
            } else if (sVideoBitrateOverride > 0 && !sExternalVideo) {
                Logger.print("video bitrate override: %d", sVideoBitrateOverride);
                mMirroringSourceCapability.videoBitrate = sVideoBitrateOverride;
            }

            mRTPStreaming = new RTPStreaming();
            mRTPStreaming.setStreamingConfig(MirroringServiceFunc.createRtpVideoConfig(mMirroringSourceCapability.videoBitrate, mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight, mMirroringSourceCapability.videoFramerate), sAudioEnabled ? MirroringServiceFunc.createRtpAudioConfig() : null, MirroringServiceFunc.createRtpSecurityConfig(mMirroringSourceCapability.masterKeys));
            mRTPStreaming.open(this, ScreenMirroringConfig.RTP.SSRC, mMirroringSinkCapability.ipAddress, mMirroringSinkCapability.videoUdpPort, mMirroringSinkCapability.audioUdpPort);

            if (ScreenMirroringConfig.Test.testMkiUpdate == true) {
                TimerUtil.schedule(() -> {
                    Logger.error("### TEST MASTER KEY UPDATE ###");
                    if (mRTPStreaming != null) mRTPStreaming.updateMasterKey();
                }, 30 * 1000);
            }

            if (ScreenMirroringConfig.Test.testOrientationChange == true) {
                TimerUtil.schedule(() -> {
                    Logger.error("### TEST ORIENTATION CHANGE ###");

                    if (mMirroringSourceCapability.videoWidth == 1920 && mMirroringSourceCapability.videoHeight == 1080) {
                        Logger.error("Change to PORTRAIT mode");
                        mMirroringSourceCapability.videoWidth = 1080;
                        mMirroringSourceCapability.videoHeight = 1920;
                    } else {
                        Logger.error("Change to LANDSCAPE mode");
                        mMirroringSourceCapability.videoWidth = 1920;
                        mMirroringSourceCapability.videoHeight = 1080;
                    }

                    mVideoCapture.stopCapture();
                    mVideoCapture.startCapture(mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight, mMirroringSourceCapability.videoBitrate, mMediaProjection, mRTPStreaming.getVideoStreamHandler());
                }, 10000, 5000);
            }

            if (sAudioEnabled) {
                if (sAudioOnly) {
                    mAudioOnlyCapture = new AudioOnlyCapture();
                    if (mMediaProjection != null) {
                        mAudioOnlyCapture.startCapture(ScreenMirroringConfig.Audio.SAMPLING_RATE, ScreenMirroringConfig.Audio.CHANNEL_COUNT, mMediaProjection, mRTPStreaming.getAudioStreamHandler());
                    }
                } else {
                    mAudioCapture = new AudioCaptureIF();
                    mAudioCapture.setErrorListener(() -> {
                        MirroringServiceIF.respondStart(getBaseContext(), false, false);
                        stop();
                    });
                    if (mMediaProjection != null) {
                        mAudioCapture.startCapture(ScreenMirroringConfig.Audio.SAMPLING_RATE, ScreenMirroringConfig.Audio.CHANNEL_COUNT, mMediaProjection, mRTPStreaming.getAudioStreamHandler());
                    }
                }
            }

            if (sExternalVideo) {
                sVideoSink = mRTPStreaming.getVideoStreamHandler();
                Logger.print("external video source enabled (LGPower encoder injection), negotiated "
                        + mMirroringSourceCapability.videoWidth + "x" + mMirroringSourceCapability.videoHeight
                        + " active " + mMirroringSourceCapability.videoActiveWidth + "x" + mMirroringSourceCapability.videoActiveHeight
                        + " " + mMirroringSourceCapability.videoOrientation
                        + " @" + mMirroringSourceCapability.videoBitrate);
                return true;
            }

            mVideoCapture = new VideoCaptureIF();
            mVideoCapture.setErrorListener(() -> {
                MirroringServiceIF.respondStart(getBaseContext(), false, false);
                stop();
            });
            mVideoCapture.startCapture(mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight, mMirroringSourceCapability.videoBitrate, mMediaProjection, mRTPStreaming.getVideoStreamHandler());
            return true;
        } catch (Exception e) {
            Logger.error(e);
            return false;
        }
    }

    private void stopCaptureAndStreaming() {
        Logger.print("stopCaptureAndStreaming");
        if (sVideoSink != null) {
            sVideoSink = null;
            MirroringService.setExternalVideo(false);
        }
        sExternalWidth = 0;
        sExternalHeight = 0;
        sExternalBitrate = 0;
        sExternalActiveWidth = 0;
        sExternalActiveHeight = 0;
        sExternalOrientation = null;
        sStreamStartMs = 0;
        if (mVideoCapture != null) mVideoCapture.stopCapture();
        mVideoCapture = null;

        if (mAudioCapture != null) mAudioCapture.stopCapture();
        mAudioCapture = null;

        if (mAudioOnlyCapture != null) mAudioOnlyCapture.stopCapture();
        mAudioOnlyCapture = null;

        if (mRTPStreaming != null) mRTPStreaming.close();
        mRTPStreaming = null;

        if (mMediaProjection != null) mMediaProjection.stop();
        mMediaProjection = null;
    }

    ///////////////////////////////////////////////////////////////////////////////////////////////
    // LG Cast fork: external video capability + stock fallback
    ///////////////////////////////////////////////////////////////////////////////////////////////

    /** Copies LGPower's external encoder geometry into the source capability sent to the TV. */
    private void applyExternalVideoCapability() {
        if (!sExternalVideo || mMirroringSourceCapability == null) return;
        if (sExternalWidth <= 0 || sExternalHeight <= 0) return;
        mMirroringSourceCapability.videoWidth = sExternalWidth;
        mMirroringSourceCapability.videoHeight = sExternalHeight;
        mMirroringSourceCapability.videoActiveWidth = (sExternalActiveWidth > 0) ? sExternalActiveWidth : sExternalWidth;
        mMirroringSourceCapability.videoActiveHeight = (sExternalActiveHeight > 0) ? sExternalActiveHeight : sExternalHeight;
        if (sExternalBitrate > 0) mMirroringSourceCapability.videoBitrate = sExternalBitrate;
        mMirroringSourceCapability.videoFramerate = ScreenMirroringConfig.Video.FRAMERATE;
        if (sExternalOrientation != null) mMirroringSourceCapability.videoOrientation = sExternalOrientation;
        mMirroringSourceCapability.screenOrientation = ScreenMirroringConst.LANDSCAPE_OR_PORTRAIT;
        Logger.print("external video capability: %dx%d active %dx%d %s bitrate=%d framerate=%d",
                mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight,
                mMirroringSourceCapability.videoActiveWidth, mMirroringSourceCapability.videoActiveHeight,
                mMirroringSourceCapability.videoOrientation, mMirroringSourceCapability.videoBitrate,
                mMirroringSourceCapability.videoFramerate);
    }

    /** Sends the updated external geometry to the TV (mirrors LG's VideoSizeInfo SET_PARAMETER). */
    private void pushExternalCapabilityUpdate() {
        applyExternalVideoCapability();
        if (mConnectionManager == null || mMirroringSourceCapability == null) {
            Logger.error("pushExternalCapabilityUpdate: TV is not connected");
            return;
        }
        try {
            JSONObject videoObj = new JSONObject();
            videoObj.put("width", mMirroringSourceCapability.videoWidth);
            videoObj.put("height", mMirroringSourceCapability.videoHeight);
            videoObj.put("activeWidth", mMirroringSourceCapability.videoActiveWidth);
            videoObj.put("activeHeight", mMirroringSourceCapability.videoActiveHeight);
            videoObj.put("orientation", mMirroringSourceCapability.videoOrientation);
            JSONObject mirroringObj = new JSONObject();
            mirroringObj.put("video", videoObj);
            Logger.print("external video capability update: %dx%d active %dx%d %s",
                    mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight,
                    mMirroringSourceCapability.videoActiveWidth, mMirroringSourceCapability.videoActiveHeight,
                    mMirroringSourceCapability.videoOrientation);
            mConnectionManager.updateSourceDeviceCapability(mirroringObj);
        } catch (Exception e) {
            Logger.error(e);
        }
    }

    /**
     * Runtime fallback: the TV already started the session with our external capability, but
     * LGPower's encoder failed. Release the external mode, restore LG's stock geometry and let
     * LG's MediaRecorder VideoCaptureIF drive the existing RTP stream.
     */
    private void startStockVideoCaptureFallback() {
        if (!sExternalVideo) {
            Logger.print("fallbackToStockVideoCapture: already using stock capture");
            return;
        }
        Logger.error("fallbackToStockVideoCapture: external encoder failed; switching to LG stock VideoCaptureIF");
        sExternalVideo = false;
        sVideoSink = null;
        sExternalWidth = 0;
        sExternalHeight = 0;
        sExternalBitrate = 0;
        sExternalActiveWidth = 0;
        sExternalActiveHeight = 0;
        sExternalOrientation = null;

        if (mMirroringSinkCapability == null || mMirroringSourceCapability == null
                || mRTPStreaming == null || mMediaProjection == null) {
            Logger.error("fallbackToStockVideoCapture: session is not ready; failing start");
            MirroringServiceIF.notifyError(getBaseContext(), MirroringServiceError.ERROR_GENERIC);
            stop();
            return;
        }
        try {
            VideoSizeInfo info = MirroringServiceFunc.createVideoSizeInfo(getBaseContext(), mMirroringSinkCapability.isDisplayLandscape());
            info.debug();
            mMirroringSourceCapability.videoWidth = info.videoWidth;
            mMirroringSourceCapability.videoHeight = info.videoHeight;
            mMirroringSourceCapability.videoActiveWidth = info.videoActiveWidth;
            mMirroringSourceCapability.videoActiveHeight = info.videoActiveHeight;
            mMirroringSourceCapability.videoOrientation = info.videoOrientation;
            int bitrate = (sVideoBitrateOverride > 0)
                    ? Math.min(sVideoBitrateOverride, STOCK_FALLBACK_MAX_BITRATE)
                    : mMirroringSourceCapability.videoBitrate;
            mMirroringSourceCapability.videoBitrate = bitrate;
            mCurrentOrientation = AppUtil.getOrientation(this);
            mCurrentScreenWidth = getResources().getConfiguration().smallestScreenWidthDp;
            if (mConnectionManager != null) {
                mConnectionManager.updateSourceDeviceCapability(info.toJSONObject(getBaseContext()));
            }
            Logger.print("fallback stock capture: %dx%d active %dx%d %s bitrate=%d",
                    info.videoWidth, info.videoHeight, info.videoActiveWidth, info.videoActiveHeight,
                    info.videoOrientation, bitrate);
            mVideoCapture = new VideoCaptureIF();
            mVideoCapture.setErrorListener(() -> {
                Logger.error("fallback stock VideoCaptureIF error");
                MirroringServiceIF.notifyError(getBaseContext(), MirroringServiceError.ERROR_GENERIC);
                stop();
            });
            mVideoCapture.startCapture(mMirroringSourceCapability.videoWidth, mMirroringSourceCapability.videoHeight,
                    mMirroringSourceCapability.videoBitrate, mMediaProjection, mRTPStreaming.getVideoStreamHandler());
        } catch (Throwable t) {
            Logger.error(t);
            MirroringServiceIF.notifyError(getBaseContext(), MirroringServiceError.ERROR_GENERIC);
            stop();
        }
    }

    private void updateVideoSizeInfo(String displayOrientation) {
        VideoSizeInfo videoSizeInfo = MirroringServiceFunc.createVideoSizeInfo(this, ScreenMirroringConst.LANDSCAPE.equals(displayOrientation));
        videoSizeInfo.debug();

        mMirroringSourceCapability.videoWidth = videoSizeInfo.videoWidth;
        mMirroringSourceCapability.videoHeight = videoSizeInfo.videoHeight;
        mMirroringSourceCapability.videoActiveWidth = videoSizeInfo.videoActiveWidth;
        mMirroringSourceCapability.videoActiveHeight = videoSizeInfo.videoActiveHeight;
        mMirroringSourceCapability.videoOrientation = videoSizeInfo.videoOrientation;
        mMirroringSinkCapability.displayOrientation = displayOrientation;

        JSONObject capabilityJson = videoSizeInfo.toJSONObject(this);
        if (mConnectionManager != null) mConnectionManager.updateSourceDeviceCapability(capabilityJson);
    }
}
