/*
 * Copyright (c) 2020 LG Electronics Inc.
 * SPDX-License-Identifier: LicenseRef-LGE-Proprietary
 *
 * LGPower fork: user-space RTP pacer and timestamp helper for LG Cast.
 */
package com.connectsdk.service.webos.lgcast.common.streaming;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * LGPower fork: paces the unretransmitted LG Cast RTP stream.
 *
 * <p>LG's native {@code RTPStreamer} pushes a whole H.264 access unit into
 * {@code appsrc ! queue ! rtph264pay ! queue ! udpsink}. {@code udpsink} is not synchronised, so a
 * 130-180 KB keyframe leaves the phone as a ~100-packet burst (80-100 Mbit/s over ~15-20 ms) even
 * when the encoder target is 6 Mbit/s. The TV's appcasting receiver and the Wi-Fi path drop runs
 * of packets inside those bursts; because appcasting has no retransmission, the TV reports a
 * full-frame {@code errMbs:6480 | IRQ_TIMEOUT} roughly 200 ms later. Round-6 TV-side capture showed
 * every decoder error corresponded 1:1 to a frame with a contiguous missing sequence run, and all
 * missing runs were inside the largest frames.
 *
 * <p>The pacer sits on loopback between the native sender and the TV: native udpsink is pointed at
 * {@code 127.0.0.1:<local>}, this class forwards to the negotiated TV IP/ports using a token bucket
 * (default 32 Mbit/s for the 6/8 Mbit/s tiers, 3x target above that) with a small 12 KB burst.
 * Audio is forwarded immediately; only video is paced. Packets are byte-for-byte untouched, so
 * SSRC/RTP headers/SRTP payloads stay intact and no RTCP is required.
 *
 * <p>The class is pure Java (no Android imports) so the pacing logic can be unit-tested on the JVM.
 */
public final class RtpPacer {
    /** Optional logging sink; supplied by RTPStreaming via LG's Logger. */
    public interface LogSink {
        void log(String message);
    }

    private static final int MAX_DATAGRAM = 2048;
    private static final int MAX_QUEUED_BYTES = 4 * 1024 * 1024;
    private static final int DEFAULT_BURST_BYTES = 12 * 1024;
    private static final long STATS_INTERVAL_NS = 5_000_000_000L;

    private final String tvIp;
    private final int tvVideoPort;
    private final int tvAudioPort;
    private final int videoRateBps;
    private final int burstBytes;
    private final boolean hasAudio;
    private final LogSink log;

    private final Object queueLock = new Object();
    private final ArrayDeque<byte[]> videoQueue = new ArrayDeque<>();
    private long queuedBytes;
    private long maxQueuedBytes;

    private final AtomicLong forwardedVideoPackets = new AtomicLong();
    private final AtomicLong forwardedVideoBytes = new AtomicLong();
    private final AtomicLong forwardedAudioPackets = new AtomicLong();
    private final AtomicLong forwardedAudioBytes = new AtomicLong();
    private final AtomicLong droppedPackets = new AtomicLong();
    private final AtomicLong sendErrors = new AtomicLong();

    private DatagramSocket videoLocal;
    private DatagramSocket videoSend;
    private DatagramSocket audioLocal;
    private DatagramSocket audioSend;
    private InetAddress tvAddress;
    private Thread videoRxThread;
    private Thread videoTxThread;
    private Thread audioRxThread;
    private volatile boolean running;
    private volatile long lastStatsAtNs;
    private volatile long firstPacketAtNs;
    private volatile long firstVideoRtpTs = -1L;
    private volatile long lastVideoRtpTs = -1L;
    private volatile long firstVideoRtpAtNs;
    private volatile long lastVideoRtpAtNs;

    public RtpPacer(
            String tvIp,
            int tvVideoPort,
            int tvAudioPort,
            int videoBitrateBps,
            boolean hasAudio,
            LogSink log) {
        this(tvIp, tvVideoPort, tvAudioPort, pacingBitrateFor(videoBitrateBps), DEFAULT_BURST_BYTES,
                hasAudio, log);
    }

    RtpPacer(
            String tvIp,
            int tvVideoPort,
            int tvAudioPort,
            int videoRateBps,
            int burstBytes,
            boolean hasAudio,
            LogSink log) {
        this.tvIp = tvIp;
        this.tvVideoPort = tvVideoPort;
        this.tvAudioPort = tvAudioPort;
        this.videoRateBps = Math.max(4_000_000, videoRateBps);
        this.burstBytes = Math.max(4 * 1024, burstBytes);
        this.hasAudio = hasAudio;
        this.log = log;
    }

    /**
     * Pacing rate for an encoder target. 6 Mbit/s "Resilient" -> 32 Mbit/s, so a 187 KB keyframe
     * is spread over ~47 ms instead of ~18 ms; 24 Mbit/s -> 72 Mbit/s keeps 24 Mbit/s usable.
     */
    public static int pacingBitrateFor(int targetBitrateBps) {
        long rate = Math.max(32_000_000L, (long) targetBitrateBps * 3L);
        return (int) Math.min(rate, 100_000_000L);
    }

    /**
     * Converts the PTS value in LG's {@code MediaData} into the nanoseconds expected by the native
     * RTP payloader.
     *
     * <p>Our external encoder injects milliseconds ({@code LgExternalVideo.nextPtsMs}); TV capture
     * showed that passing {@code pts * 90} made the native payloader treat every frame as
     * ~1.5 microseconds, so the 90 kHz RTP clock advanced only 47 ticks in 5.8 s (8 Hz instead of
     * 90 kHz) while audio timestamps were correct. LG's stock {@code VideoCaptureIF} fills
     * {@code MediaData.pts} with a 90 kHz MPEG-TS PES PTS, so its legacy {@code * 90} conversion is
     * left untouched here.
     */
    public static long videoTimestampNanos(long mediaDataPts, boolean externalVideo) {
        return externalVideo ? mediaDataPts * 1_000_000L : mediaDataPts * 90L;
    }

    /** Starts loopback receivers and forwarding threads. Returns false if any socket fails. */
    public synchronized boolean start() {
        if (running) return true;
        try {
            tvAddress = InetAddress.getByName(tvIp);
            InetAddress loopback = InetAddress.getByName("127.0.0.1");

            videoLocal = new DatagramSocket(0, loopback);
            videoLocal.setReceiveBufferSize(2 * 1024 * 1024);
            videoSend = new DatagramSocket();
            videoSend.setSendBufferSize(512 * 1024);
            videoSend.setReceiveBufferSize(64 * 1024);

            if (hasAudio) {
                audioLocal = new DatagramSocket(0, loopback);
                audioLocal.setReceiveBufferSize(512 * 1024);
                audioSend = new DatagramSocket();
                audioSend.setSendBufferSize(128 * 1024);
                audioSend.setReceiveBufferSize(64 * 1024);
            }

            running = true;
            firstPacketAtNs = 0L;
            lastStatsAtNs = System.nanoTime();
            firstVideoRtpTs = -1L;
            lastVideoRtpTs = -1L;
            firstVideoRtpAtNs = 0L;
            lastVideoRtpAtNs = 0L;

            videoRxThread = new Thread(this::videoReceiveLoop, "lgcast-pacer-vrx");
            videoTxThread = new Thread(this::videoTransmitLoop, "lgcast-pacer-vtx");
            videoRxThread.setDaemon(true);
            videoTxThread.setDaemon(true);
            videoRxThread.start();
            videoTxThread.start();
            if (hasAudio) {
                audioRxThread = new Thread(this::audioReceiveLoop, "lgcast-pacer-arx");
                audioRxThread.setDaemon(true);
                audioRxThread.start();
            }
            log("pacer active: tv=" + tvIp + " video=" + tvVideoPort + " audio=" + tvAudioPort
                    + " videoRate=" + (videoRateBps / 1_000_000.0) + "Mbps burst=" + (burstBytes / 1024) + "KB"
                    + " localVideo=" + videoLocal.getLocalPort()
                    + (hasAudio ? " localAudio=" + audioLocal.getLocalPort() : ""));
            return true;
        } catch (Throwable t) {
            log("pacer start failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            close();
            return false;
        }
    }

    public int getVideoLocalPort() {
        return videoLocal != null ? videoLocal.getLocalPort() : -1;
    }

    public int getAudioLocalPort() {
        return audioLocal != null ? audioLocal.getLocalPort() : -1;
    }

    public boolean isRunning() {
        return running;
    }

    /** Stops receiving/forwarding and logs a final summary. Idempotent. */
    public synchronized void close() {
        boolean wasRunning = running;
        running = false;
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        closeQuietly(videoLocal);
        closeQuietly(audioLocal);
        closeQuietly(videoSend);
        closeQuietly(audioSend);
        if (videoRxThread != null) videoRxThread.interrupt();
        if (videoTxThread != null) videoTxThread.interrupt();
        if (audioRxThread != null) audioRxThread.interrupt();
        joinQuietly(videoRxThread);
        joinQuietly(videoTxThread);
        joinQuietly(audioRxThread);
        videoRxThread = null;
        videoTxThread = null;
        audioRxThread = null;
        videoLocal = null;
        audioLocal = null;
        videoSend = null;
        audioSend = null;
        if (wasRunning) log(summary());
    }

    public String summary() {
        long durationMs = firstPacketAtNs > 0
                ? Math.max(1L, (System.nanoTime() - firstPacketAtNs) / 1_000_000L)
                : 0L;
        long vBytes = forwardedVideoBytes.get();
        double mbps = durationMs > 0 ? vBytes * 8.0 / durationMs / 1000.0 : 0.0;
        long rtpDelta = 0L;
        long rtpExpected = 0L;
        long rtpClockHz = 0L;
        if (firstVideoRtpTs >= 0L && lastVideoRtpTs >= 0L && lastVideoRtpAtNs > firstVideoRtpAtNs) {
            rtpDelta = lastVideoRtpTs - firstVideoRtpTs;
            if (rtpDelta < 0L) rtpDelta += (1L << 32);
            double seconds = (lastVideoRtpAtNs - firstVideoRtpAtNs) / 1_000_000_000.0;
            rtpExpected = (long) (seconds * 90_000.0);
            rtpClockHz = seconds > 0.0 ? (long) (rtpDelta / seconds) : 0L;
        }
        return "pacer summary: video=" + forwardedVideoPackets.get() + "pkts/" + (vBytes / 1024) + "KB"
                + " avg=" + String.format(java.util.Locale.US, "%.2f", mbps) + "Mbps"
                + " audio=" + forwardedAudioPackets.get() + "pkts/" + (forwardedAudioBytes.get() / 1024) + "KB"
                + " maxQueue=" + (maxQueuedBytes / 1024) + "KB"
                + " dropped=" + droppedPackets.get() + " sendErrors=" + sendErrors.get()
                + " rtpTsDelta=" + rtpDelta + " rtpExpected=" + rtpExpected
                + " rtpClockHz=" + rtpClockHz
                + " rate=" + (videoRateBps / 1_000_000.0) + "Mbps burst=" + (burstBytes / 1024) + "KB"
                + " duration=" + durationMs + "ms";
    }

    private void videoReceiveLoop() {
        byte[] buffer = new byte[MAX_DATAGRAM];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (running) {
            try {
                packet.setLength(buffer.length);
                videoLocal.receive(packet);
                int length = packet.getLength();
                if (length <= 0) continue;
                long now = System.nanoTime();
                if (firstPacketAtNs == 0L) firstPacketAtNs = now;
                byte[] copy = Arrays.copyOf(packet.getData(), length);
                if (length >= 12) {
                    long rtpTs = ((copy[4] & 0xFFL) << 24)
                            | ((copy[5] & 0xFFL) << 16)
                            | ((copy[6] & 0xFFL) << 8)
                            | (copy[7] & 0xFFL);
                    if (firstVideoRtpTs < 0L) {
                        firstVideoRtpTs = rtpTs;
                        firstVideoRtpAtNs = now;
                    }
                    lastVideoRtpTs = rtpTs;
                    lastVideoRtpAtNs = now;
                }
                enqueueVideo(copy);
            } catch (SocketException e) {
                if (!running) break;
                // A transient receive error must not kill the pacer; brief backoff.
                LockSupport.parkNanos(1_000_000L);
            } catch (Throwable t) {
                if (!running) break;
                sendErrors.incrementAndGet();
                log("pacer video receive error: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                LockSupport.parkNanos(1_000_000L);
            }
        }
    }

    private void enqueueVideo(byte[] packet) {
        boolean dropped = false;
        synchronized (queueLock) {
            videoQueue.addLast(packet);
            queuedBytes += packet.length;
            if (queuedBytes > maxQueuedBytes) {
                maxQueuedBytes = queuedBytes;
            }
            while (queuedBytes > MAX_QUEUED_BYTES && !videoQueue.isEmpty()) {
                byte[] old = videoQueue.pollFirst();
                queuedBytes -= old.length;
                droppedPackets.incrementAndGet();
                dropped = true;
            }
            queueLock.notifyAll();
        }
        if (dropped) logDrop();
    }

    private void videoTransmitLoop() {
        double tokens = burstBytes * 8.0;
        long lastRefillNs = System.nanoTime();
        while (running) {
            byte[] packet;
            synchronized (queueLock) {
                while (running && videoQueue.isEmpty()) {
                    try {
                        queueLock.wait(100L);
                    } catch (InterruptedException e) {
                        if (!running) return;
                    }
                }
                if (!running) return;
                packet = videoQueue.pollFirst();
                if (packet == null) continue;
                queuedBytes -= packet.length;
            }

            double needBits = (packet.length + 28L) * 8.0;
            while (running) {
                long now = System.nanoTime();
                tokens = Math.min(burstBytes * 8.0, tokens + (now - lastRefillNs) / 1_000_000_000.0 * videoRateBps);
                lastRefillNs = now;
                if (tokens >= needBits) {
                    tokens -= needBits;
                    break;
                }
                double waitNs = (needBits - tokens) / videoRateBps * 1_000_000_000.0;
                LockSupport.parkNanos(Math.max(200_000L, Math.min((long) waitNs, 5_000_000L)));
            }
            if (!running) break;
            if (sendVideo(packet)) {
                forwardedVideoPackets.incrementAndGet();
                forwardedVideoBytes.addAndGet(packet.length);
            }
            maybeLogStats();
        }
    }

    private void audioReceiveLoop() {
        byte[] buffer = new byte[MAX_DATAGRAM];
        DatagramPacket incoming = new DatagramPacket(buffer, buffer.length);
        while (running) {
            try {
                incoming.setLength(buffer.length);
                audioLocal.receive(incoming);
                int length = incoming.getLength();
                if (length <= 0) continue;
                byte[] copy = Arrays.copyOf(incoming.getData(), length);
                if (sendAudio(copy)) {
                    forwardedAudioPackets.incrementAndGet();
                    forwardedAudioBytes.addAndGet(length);
                }
            } catch (SocketException e) {
                if (!running) break;
                LockSupport.parkNanos(1_000_000L);
            } catch (Throwable t) {
                if (!running) break;
                sendErrors.incrementAndGet();
                log("pacer audio forward error: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                LockSupport.parkNanos(1_000_000L);
            }
        }
    }

    private boolean sendVideo(byte[] packet) {
        try {
            videoSend.send(new DatagramPacket(packet, packet.length, tvAddress, tvVideoPort));
            return true;
        } catch (Throwable t) {
            sendErrors.incrementAndGet();
            return false;
        }
    }

    private boolean sendAudio(byte[] packet) {
        try {
            audioSend.send(new DatagramPacket(packet, packet.length, tvAddress, tvAudioPort));
            return true;
        } catch (Throwable t) {
            sendErrors.incrementAndGet();
            return false;
        }
    }

    private void maybeLogStats() {
        long now = System.nanoTime();
        if (now - lastStatsAtNs < STATS_INTERVAL_NS) return;
        lastStatsAtNs = now;
        log("pacer stats: video=" + forwardedVideoPackets.get() + "pkts/" + (forwardedVideoBytes.get() / 1024) + "KB"
                + " audio=" + forwardedAudioPackets.get() + "pkts/" + (forwardedAudioBytes.get() / 1024) + "KB"
                + " queue=" + (queuedBytes / 1024) + "KB maxQueue=" + (maxQueuedBytes / 1024) + "KB"
                + " dropped=" + droppedPackets.get() + " sendErrors=" + sendErrors.get());
    }

    private void logDrop() {
        long dropped = droppedPackets.get();
        if (dropped == 1 || dropped % 50 == 0) {
            log("pacer queue overflow: dropped " + dropped + " packet(s), queue=" + (queuedBytes / 1024)
                    + "KB max=" + (MAX_QUEUED_BYTES / 1024) + "KB");
        }
    }

    private void log(String message) {
        if (log != null) {
            try {
                log.log(message);
            } catch (Throwable ignored) {
                // Logging must never break streaming.
            }
        }
    }

    private static void closeQuietly(DatagramSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null) return;
        try {
            thread.join(300L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
