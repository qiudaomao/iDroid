// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import android.util.Log;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Hardware video sessions on an app-private socket. */
final class VideoDecoderLink implements Closeable {
    private static final String TAG = "iDroidVideo";
    private static final int EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
    private static final int PAUSE_MS = 5 * 60 * 1000;
    private static final int MAX_REPLAY_BYTES = 16 * 1024 * 1024;
    static int maxReplayBytes = MAX_REPLAY_BYTES;
    private static final Set<String> BLOCK_MODEL_UNSUPPORTED = ConcurrentHashMap.newKeySet();

    static void clearBlockModelCacheForTest() {
        BLOCK_MODEL_UNSUPPORTED.clear();
    }
    private final File path;
    private final boolean mac;
    private final boolean surfaces;
    private final int maxSessions;
    private final int available;
    private LocalSocket bound;
    private final HashSet<LocalSocket> current = new HashSet<>(); // guarded by this
    private volatile boolean closed;

    VideoDecoderLink(File path, boolean mac, boolean surfaces, int maxSessions) {
        this.path = path;
        this.mac = mac;
        this.surfaces = surfaces;
        this.maxSessions = maxSessions;
        available = Build.VERSION.SDK_INT >= 29 ? capabilities(mac, surfaces) : 0;
    }

    boolean supportsFlag(String flag) {
        switch (flag) {
            case "--avc-decoder": return (available & AvcProtocol.AVC) != 0;
            case "--hevc-decoder": return (available & AvcProtocol.HEVC) != 0;
            case "--vp9-decoder": return (available & AvcProtocol.VP9) != 0;
            case "--av1-decoder": return (available & AvcProtocol.AV1) != 0;
            default: return false;
        }
    }

    // The boot may outlive Android's app process. Remember what the running
    // kernel was given, independently of edits to ikernel.args for the next boot.
    // Keep the AVC marker and socket names when reattaching to an existing boot.
    private static final String ENABLED = "avc.enabled";

    static VideoDecoderLink forBoot(File home, java.util.List<String> requested, boolean mac) {
        return forBoot(home, requested, mac, mac, mac ? 2 : 1);
    }

    static VideoDecoderLink forBoot(File home, java.util.List<String> requested, boolean mac,
                                    boolean surfaces, int maxSessions) {
        File marker = new File(home, ENABLED);
        marker.delete();
        if (requested.isEmpty()) return null;
        VideoDecoderLink link = listen(home, mac, surfaces, maxSessions);
        if (link != null) {
            // Do not advertise hardware-rated factories backed only by software codecs on any guest.
            requested.removeIf(flag -> !link.supportsFlag(flag));
            if (requested.isEmpty()) {
                link.close();
                return null;
            }
            try {
                if (!marker.createNewFile()) throw new IOException("Stale video decoder marker");
            } catch (IOException e) {
                link.close();
                Log.w(TAG, "Cannot record video decoder boot, keeping the guest decoder");
                return null;
            }
        }
        return link;
    }

    static VideoDecoderLink reattach(File home, boolean mac) {
        return reattach(home, mac, mac, mac ? 2 : 1);
    }

    static VideoDecoderLink reattach(File home, boolean mac, boolean surfaces, int maxSessions) {
        return new File(home, ENABLED).isFile() ? listen(home, mac, surfaces, maxSessions) : null;
    }

    private static VideoDecoderLink listen(File home, boolean mac, boolean surfaces, int maxSessions) {
        try {
            VideoDecoderLink link = new VideoDecoderLink(new File(home, "avc.sock"), mac, surfaces, maxSessions);
            link.start();
            return link;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Video link unavailable, keeping the guest decoder");
            return null;
        }
    }

    synchronized void start() throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Hardware codec identification requires API 29");
        if (closed || bound != null) throw new IllegalStateException("Link already used");
        // An app process killed without close() can leave its socket name behind.
        try {
            StructStat old = Os.lstat(path.getPath());
            if (!OsConstants.S_ISSOCK(old.st_mode) || old.st_uid != android.os.Process.myUid() || !path.delete())
                throw new IOException("Video socket path in use");
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw new IOException(e);
        }
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        LocalServerSocket listener = null;
        try {
            socket.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            bound = socket;
            listener = new LocalServerSocket(socket.getFileDescriptor());
            final LocalServerSocket server = listener;
            new Thread(() -> serve(server), "video-link").start();
        } catch (IOException | RuntimeException e) {
            if (bound != null) path.delete();
            bound = null;
            if (listener != null) try { listener.close(); } catch (IOException ignored) {}
            socket.close();
            throw e;
        }
    }

    private static void shutdown(LocalSocket socket) {
        FileDescriptor fd = socket.getFileDescriptor();
        if (fd != null) {
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) {}
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (LocalSocket peer : current) shutdown(peer);
        if (bound != null) {
            shutdown(bound); // wake accept(); the listener thread owns the descriptors
        }
    }

    private void serve(LocalServerSocket listener) {
        try {
            while (!closed) {
                LocalSocket peer = listener.accept();
                synchronized (this) {
                    // The macOS wallpaper player and tvOS IdleScreen prepare the next loop while
                    // playback is active. Never queue a new request behind a paused player.
                    if (closed || current.size() >= maxSessions) {
                        peer.close();
                        continue;
                    }
                    current.add(peer);
                    new Thread(() -> servePeer(peer), "video-decoder").start();
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "Video listener stopped");
        } finally {
            close();
            try { listener.close(); } catch (IOException ignored) {}
            try { bound.close(); } catch (IOException ignored) {}
        }
    }

    private synchronized void finished(LocalSocket peer) {
        current.remove(peer);
    }

    private void servePeer(LocalSocket socket) {
        try {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000); // LocalSocket sets both SO_RCVTIMEO and SO_SNDTIMEO
            try {
                socket.setSendBufferSize(4 * 1024 * 1024);
                socket.setReceiveBufferSize(512 * 1024);
            } catch (IOException ignored) {}
            // connect() alone cannot distinguish a busy listener. Only an admitted
            // client should take over from the guest's existing decoder factory.
            socket.getOutputStream().write(available);
            if ((available & ~AvcProtocol.SURFACES) == 0x80) return;
            DataInputStream in = new DataInputStream(new LocalSocketInput(socket.getInputStream()));
            int magic = in.readInt();
            if (magic == AvcProtocol.FULL_RANGE_PROBE) {
                socket.getOutputStream().write(1);
                magic = in.readInt();
            }
            if (magic != AvcProtocol.AERIAL_REQUEST) {
                new Session().run(socket, in, magic, null);
                return;
            }
            if ((available & AvcProtocol.AERIAL) == 0) throw new IOException("Aerial unavailable");
            try (AerialDecoder aerial = AerialDecoder.open(path.getParentFile(), socket.getPeerCredentials().getPid())) {
                socket.getOutputStream().write(aerial != null ? 1 : 0);
                if (aerial != null) new Session().run(socket, in, in.readInt(), aerial);
            }
        } catch (EOFException ignored) {
            // The guest can abandon a session without draining it, e.g. on a seek.
        } catch (IOException | ErrnoException | RuntimeException e) {
            if (!closed) Log.w(TAG, "Video session ended: " + e);
        } finally {
            finished(socket);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    // The factory runs before the stream headers are available. Only offer HEVC
    // when both Main and Main 10 can be served. A missing capability keeps the
    // guest factory in charge. The actual stream is checked again in decoder().
    private static int capabilities(boolean mac, boolean surfaces) {
        boolean avc = supports(MediaFormat.MIMETYPE_VIDEO_AVC, false);
        boolean main = Build.VERSION.SDK_INT >= 33 && supports(MediaFormat.MIMETYPE_VIDEO_HEVC, false);
        int mask = AvcProtocol.admission(avc, main, main && supports(MediaFormat.MIMETYPE_VIDEO_HEVC, true));
        if (surfaces) mask |= AvcProtocol.SURFACES;
        if (supports(MediaFormat.MIMETYPE_VIDEO_VP9, false)) mask |= AvcProtocol.VP9;
        if (supports(MediaFormat.MIMETYPE_VIDEO_AV1, false)) mask |= AvcProtocol.AV1;
        if (mac && (mask & AvcProtocol.HEVC) != 0) mask |= AvcProtocol.AERIAL;
        return mask;
    }

    private static void outputFormat(MediaFormat format, String mime, boolean tenBit) {
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, tenBit ?
                CodecCapabilities.COLOR_FormatYUVP010 : CodecCapabilities.COLOR_FormatYUV420Flexible);
        if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime))
            format.setInteger(MediaFormat.KEY_PROFILE, tenBit ?
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 :
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
        else if (MediaFormat.MIMETYPE_VIDEO_VP9.equals(mime))
            format.setInteger(MediaFormat.KEY_PROFILE, tenBit ?
                    MediaCodecInfo.CodecProfileLevel.VP9Profile2 : MediaCodecInfo.CodecProfileLevel.VP9Profile0);
        else if (MediaFormat.MIMETYPE_VIDEO_AV1.equals(mime))
            format.setInteger(MediaFormat.KEY_PROFILE, tenBit ?
                    MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 : MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8);
    }

    private static boolean supports(String mime, boolean tenBit) {
        try {
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, mime);
            outputFormat(format, mime, tenBit);
            return select(format, mime, tenBit) != null;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static String select(MediaFormat format, String mime, boolean tenBit) {
        String fallbackName = null;
        boolean fallbackSemiPlanar = false;
        int required = tenBit ? CodecCapabilities.COLOR_FormatYUVP010 :
                CodecCapabilities.COLOR_FormatYUV420Flexible;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || info.isAlias() || !info.isHardwareAccelerated() || info.isSoftwareOnly())
                continue;
            for (String type : info.getSupportedTypes()) {
                if (!mime.equalsIgnoreCase(type)) continue;
                CodecCapabilities caps = info.getCapabilitiesForType(type);
                if (!caps.isFormatSupported(format)) continue;
                boolean readable = false, semiPlanar = false;
                for (int color : caps.colorFormats) {
                    if (color == required) readable = true;
                    if (color == CodecCapabilities.COLOR_FormatYUV420SemiPlanar) semiPlanar = true;
                }
                if (!readable) continue;
                boolean lowLatency = Build.VERSION.SDK_INT >= 30
                        && caps.isFeatureSupported(CodecCapabilities.FEATURE_LowLatency);
                boolean useSemi = !tenBit && semiPlanar && format.containsKey(MediaFormat.KEY_WIDTH);
                if (useSemi) {
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
                    useSemi = caps.isFormatSupported(format);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, required);
                }
                if (lowLatency) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    if (useSemi) format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
                    return info.getName();
                }
                if (fallbackName == null) {
                    fallbackName = info.getName();
                    fallbackSemiPlanar = useSemi;
                }
            }
        }
        if (fallbackName != null && fallbackSemiPlanar)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
        return fallbackName;
    }

    static MediaCodec decoder(MediaFormat format, String mime, boolean tenBit) throws IOException {
        String name = select(format, mime, tenBit);
        // AVC can crop its last 16-line macroblock row. Probe the coded height
        // only if the visible size was refused, then still require an exact crop.
        if (name == null && MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
            int height = format.getInteger(MediaFormat.KEY_HEIGHT);
            int codedHeight = (height + 15) & ~15;
            if (height != codedHeight) {
                format.setInteger(MediaFormat.KEY_HEIGHT, codedHeight);
                name = select(format, mime, tenBit);
            }
        }
        if (name != null) return MediaCodec.createByCodecName(name);
        if (tenBit) Log.w(TAG, "No hardware decoder with advertised P010 output for " + mime);
        throw new IOException("No compatible hardware decoder");
    }

    static boolean isSemiPlanar(MediaFormat format) {
        return format.containsKey(MediaFormat.KEY_COLOR_FORMAT)
                && format.getInteger(MediaFormat.KEY_COLOR_FORMAT) == CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    }

    private static boolean reclaimed(RuntimeException e) {
        return e instanceof MediaCodec.CodecException && ((MediaCodec.CodecException) e)
                .getErrorCode() == MediaCodec.CodecException.ERROR_RECLAIMED;
    }

    static boolean startDecoder(MediaCodec codec, MediaFormat format) {
        return startDecoder(codec, format, false, 0);
    }

    static boolean startDecoder(MediaCodec codec, MediaFormat format, boolean aerial) {
        return startDecoder(codec, format, aerial, 0);
    }

    static boolean startDecoder(MediaCodec codec, MediaFormat format, boolean aerial, int flags) {
        try {
            return startWithFormat(codec, format, aerial, flags);
        } catch (IllegalArgumentException | IllegalStateException e) {
            if (flags != 0 || !isSemiPlanar(format) || reclaimed(e)) throw e;
            Log.w(TAG, "Retrying decoder with flexible YUV output", e);
            codec.reset();
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible);
            return startWithFormat(codec, format, aerial, 0);
        }
    }

    // The guest knows the presentation times. A player can wait for each
    // picture before it submits the next sample, even with B frames.
    private static boolean startWithFormat(MediaCodec codec, MediaFormat format, boolean aerial, int flags) {
        String mime = format.getString(MediaFormat.KEY_MIME);
        if (Build.VERSION.SDK_INT >= 31
                && (aerial || MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)
                    || MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)
                    || MediaFormat.MIMETYPE_VIDEO_VP9.equals(mime)
                    || MediaFormat.MIMETYPE_VIDEO_AV1.equals(mime))) {
            String param = null;
            int value = 0;
            try {
                java.util.List<String> params = codec.getSupportedVendorParameters();
                if (params.contains("vendor.qti-ext-dec-picture-order.enable")) {
                    param = "vendor.qti-ext-dec-picture-order.enable";
                    value = 1;
                } else if (params.contains("vendor.sec-dec-output.display-delay.value")) {
                    param = "vendor.sec-dec-output.display-delay.value";
                    value = 0;
                }
            } catch (IllegalArgumentException | IllegalStateException e) {
                Log.w(TAG, "Could not query decode order", e);
            }
            if (param != null) {
                // 仅在解码器明确支持时请求按解码顺序返回，时间戳标签仍交给客体配对。
                MediaFormat ordered = new MediaFormat(format);
                ordered.setInteger(param, value);
                try {
                    codec.configure(ordered, null, null, flags);
                    codec.start();
                    return true;
                } catch (IllegalArgumentException | IllegalStateException e) {
                    if (isSemiPlanar(format) || reclaimed(e)) throw e;
                    if (aerial) return false;
                    Log.w(TAG, "AVC decode order unavailable, retrying the default configuration", e);
                    codec.reset();
                }
            }
        }
        if (aerial) return false;
        codec.configure(format, null, null, flags);
        codec.start();
        return false;
    }

    private static final class OutputSlot {
        final int index;
        final MediaCodec.BufferInfo info;
        final MediaFormat format;
        final RuntimeException error;

        OutputSlot(int index, MediaCodec.BufferInfo info, MediaFormat format, RuntimeException error) {
            this.index = index;
            this.info = info;
            this.format = format;
            this.error = error;
        }
    }

    private static final class ReplayUnit {
        final byte[] bytes;
        final long pts;

        ReplayUnit(byte[] bytes, long pts) {
            this.bytes = bytes;
            this.pts = pts;
        }
    }

    private final class Session {
        private boolean decodeOrder;
        private boolean packetZeroDelay;
        private boolean blockModel;
        private boolean blockConfirmed;
        private String blockKey;
        private String[] codecNames;
        private HandlerThread callbackThread;
        private LinkedBlockingQueue<Integer> inputIds;
        private LinkedBlockingQueue<OutputSlot> outputSlots;
        private ArrayList<ReplayUnit> replayUnits;
        private int replayBytes;
        private boolean replayEos;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private AvcProtocol stream;
        private MediaCodec codec;
        private MediaFormat format;
        private CameraYuv packer;
        private byte[] pixels;
        private VideoFrames frames;
        private long delivered;
        private int decoderRange = AvcProtocol.COLOR_RANGE_UNKNOWN;
        private boolean loggedReveal;
        private boolean outputEos, semiPlanar, p010;

        private void stopCallbackThread() {
            HandlerThread t = callbackThread;
            callbackThread = null;
            if (t != null) {
                t.quitSafely();
                try {
                    t.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        void run(LocalSocket socket, DataInputStream in, int magic, AerialDecoder aerial)
                throws IOException, ErrnoException {
            stream = new AvcProtocol(in, magic, aerial != null);
            if (stream.surfaces && !surfaces) throw new IOException("Unexpected surface request");
            if ((stream.vp9 && (available & AvcProtocol.VP9) == 0)
                    || (stream.av1 && (available & AvcProtocol.AV1) == 0))
                throw new IOException("Unsupported video codec");
            frames = new VideoFrames(socket, in, stream);
            p010 = stream.tenBit && !stream.aerial;
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            StructPollfd input = new StructPollfd();
            input.fd = socket.getFileDescriptor();
            input.events = (short) OsConstants.POLLIN;
            StructPollfd[] poll = {input};
            String mime = stream.vp9 ? MediaFormat.MIMETYPE_VIDEO_VP9 : stream.av1 ? MediaFormat.MIMETYPE_VIDEO_AV1
                    : stream.hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            String name = stream.vp9 ? "VP9" : stream.av1 ? "AV1"
                    : stream.hevc ? (stream.tenBit ? "HEVC Main10" : "HEVC") : "AVC";
            if (stream.tenBit && Build.VERSION.SDK_INT < 33) {
                Log.w(TAG, "10-bit video requires P010 support on API 33+");
                return;
            }
            MediaFormat format = MediaFormat.createVideoFormat(mime, stream.width, stream.height);
            outputFormat(format, mime, stream.tenBit);
            if (stream.csd0 != null) format.setByteBuffer("csd-0", stream.csd0);
            if (!stream.hevc && stream.pps != null) format.setByteBuffer("csd-1", stream.pps);
            // Only this worker accesses or releases the codec. close() just wakes the socket.
            if (closed) return;
            this.format = format;
            codec = stream.aerial ? aerial.codec : decoder(format, mime, stream.tenBit);
            if (!stream.aerial) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                blockKey = codec.getName() + ":" + mime + ":" + (p010 ? "10" : "8");
            }
            try {
                if (stream.aerial) {
                    decodeOrder = true;
                } else {
                    // On API 30+, MediaCodec block model delivers P010 GraphicBlocks directly as
                    // standard 3-plane HardwareBuffers, bypassing CCodec's ~25 MB/frame 4K 10-bit
                    // ByteBuffer copy on CodecLooper. Keep 8-bit streams on the Image path because
                    // Qualcomm 8-bit block buffers use vendor-opaque HAL_PIXEL_FORMAT_YCbCr_420_SP_VENUS
                    // (0x7fa30c04, planes=1), which AHardwareBuffer_lockPlanes cannot unpack.
                    if (Build.VERSION.SDK_INT >= 30 && DisplayLink.LOADED && p010
                            && !BLOCK_MODEL_UNSUPPORTED.contains(blockKey)) {
                        try {
                            codecNames = new String[]{codec.getName()};
                            MediaCodec.LinearBlock probe = MediaCodec.LinearBlock.obtain(64, codecNames);
                            probe.recycle();
                            final LinkedBlockingQueue<Integer> inQ = new LinkedBlockingQueue<>();
                            final LinkedBlockingQueue<OutputSlot> outQ = new LinkedBlockingQueue<>();
                            inputIds = inQ;
                            outputSlots = outQ;
                            replayUnits = new ArrayList<>();
                            replayBytes = 0;
                            replayEos = false;
                            callbackThread = new HandlerThread("video-codec-cb");
                            callbackThread.start();
                            codec.setCallback(new MediaCodec.Callback() {
                                @Override public void onInputBufferAvailable(MediaCodec mc, int index) {
                                    inQ.offer(index);
                                }
                                @Override public void onOutputBufferAvailable(MediaCodec mc, int index,
                                                                              MediaCodec.BufferInfo bi) {
                                    MediaCodec.BufferInfo copy = new MediaCodec.BufferInfo();
                                    copy.set(bi.offset, bi.size, bi.presentationTimeUs, bi.flags);
                                    outQ.offer(new OutputSlot(index, copy, null, null));
                                }
                                @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                                    outQ.offer(new OutputSlot(-1, null, null, e));
                                }
                                @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat fmt) {
                                    outQ.offer(new OutputSlot(MediaCodec.INFO_OUTPUT_FORMAT_CHANGED, null, fmt, null));
                                }
                            }, new Handler(callbackThread.getLooper()));
                            decodeOrder = startDecoder(codec, format, false,
                                    MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL);
                            blockModel = true;
                        } catch (RuntimeException e) {
                            if (reclaimed(e)) throw e;
                            Log.w(TAG, "Block model unavailable, falling back to ByteBuffer", e);
                            BLOCK_MODEL_UNSUPPORTED.add(blockKey);
                            blockModel = false;
                            replayUnits = null;
                            codec.reset();
                            codec.setCallback(null);
                            stopCallbackThread();
                            inputIds = null;
                            outputSlots = null;
                        }
                    }
                    if (!blockModel) {
                        decodeOrder = startDecoder(codec, format, false, 0);
                    }
                }
                semiPlanar = stream.aerial ? aerial.semiPlanar : !p010 && isSemiPlanar(format);
                if (!p010) packer = new CameraYuv(stream.width, stream.height, 0);
                int layers = stream.aerial ? aerial.configure(stream) : 0;
                Log.i(TAG, name + " decoder=" + codec.getName() + " output=" + frames.width + "x" + frames.height
                        + " decodeOrder=" + decodeOrder + " keepFull=" + stream.keepFullRange
                        + " block=" + blockModel);
                out.writeInt(p010 ? (stream.keepFullRange ? 11 : 10) : (stream.keepFullRange ? 1 : 0));
                if (stream.aerial) {
                    out.writeInt(layers);
                    out.writeInt(frames.width);
                    out.writeInt(frames.height);
                }
                while (!closed) {
                    // 暂停时只延长两次请求间的等待，读半包或写回受阻仍按 5 秒超时。
                    if (Os.poll(poll, PAUSE_MS) == 0 || closed) return;
                    int size = stream.readSample();
                    if (closed) return;
                    if (stream.aerial) {
                        if (size == 0) break; // no guest frames outstanding, discard unrequested predictions
                        long deadline = SystemClock.elapsedRealtime() + 2000;
                        boolean matched = false;
                        while (!matched || stream.awaitingLatest()) {
                            if (closed || outputEos || SystemClock.elapsedRealtime() >= deadline)
                                throw new IOException("Timed out waiting for Aerial picture");
                            if (!matched) matched = aerial.trySubmit(stream);
                            if (matched) aerial.readAhead(stream);
                            receive(out, 2000);
                        }
                        stream.checkReply(outputEos, true);
                    } else submit(out, size);
                    if (size == 0) break;
                    out.writeInt(0); // no more frames in this reply
                }
            } finally {
                frames.close();
                if (!stream.aerial) codec.release();
                stopCallbackThread();
                Log.i(TAG, name + " frames=" + delivered + " submitted=" + stream.submitted()
                        + (stream.packetRevealed() > 0 ? " revealed=" + stream.packetRevealed() : "")
                        + " direct=" + frames.direct);
            }
            // The guest can open the next session as soon as it reads the EOS reply.
            // Make the slot available first. The old peer's finally cannot clear a new one.
            finished(socket);
            if (!closed) out.writeInt(0);
        }

        private int dequeueInput(DataOutputStream out) throws IOException, ErrnoException {
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (blockModel) {
                Integer id;
                try {
                    id = inputIds.poll(2, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for codec input");
                }
                if (id != null) return id;
                receive(out, 0);
                if (!blockModel) {
                    deadline = SystemClock.elapsedRealtime() + 2000;
                    break;
                }
                if (closed || outputEos || SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("No codec input buffer");
            }
            int index;
            while ((index = codec.dequeueInputBuffer(2000)) < 0) {
                // The decoder may need an output buffer back before accepting input.
                receive(out, 0);
                if (closed || outputEos || SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("No codec input buffer");
            }
            return index;
        }

        private void fallbackToImageDecoder(DataOutputStream out, boolean cacheUnsupported)
                throws IOException, ErrnoException {
            Log.w(TAG, "Block model failed before confirmation for " + blockKey
                    + (cacheUnsupported ? "" : " (session-only)") + ", replaying on Image decoder");
            if (cacheUnsupported && blockKey != null) BLOCK_MODEL_UNSUPPORTED.add(blockKey);
            ArrayList<ReplayUnit> units = replayUnits;
            boolean sendEos = replayEos;
            replayUnits = null;
            replayBytes = 0;
            replayEos = false;
            blockModel = false;
            blockConfirmed = false;
            outputEos = false;
            decoderRange = AvcProtocol.COLOR_RANGE_UNKNOWN;
            codec.reset();
            codec.setCallback(null);
            stopCallbackThread();
            inputIds = null;
            outputSlots = null;
            decodeOrder = startDecoder(codec, format, false, 0);
            if (units != null) {
                for (ReplayUnit u : units) {
                    int idx = dequeueInput(out);
                    ByteBuffer dst = codec.getInputBuffer(idx);
                    if (dst == null || dst.remaining() < u.bytes.length)
                        throw new IOException("No codec input buffer for replay");
                    dst.put(u.bytes);
                    codec.queueInputBuffer(idx, 0, u.bytes.length, u.pts, 0);
                }
            }
            if (sendEos) {
                int idx = dequeueInput(out);
                codec.queueInputBuffer(idx, 0, 0, 0, EOS);
            }
        }

        private void submit(DataOutputStream out, int size) throws IOException, ErrnoException {
            boolean eos = size == 0;
            long prevRevealed = stream.packetRevealed();
            byte[] pendingBytes = null;
            long pendingPts = 0;
            if (blockModel && !blockConfirmed && !eos) {
                pendingBytes = new byte[size];
                pendingPts = stream.putSample(ByteBuffer.wrap(pendingBytes));
                if (replayBytes + size > maxReplayBytes) {
                    fallbackToImageDecoder(out, false);
                }
            }
            int index = dequeueInput(out);
            if (blockModel) {
                if (!blockConfirmed) {
                    if (eos) {
                        replayEos = true;
                    } else if (pendingBytes != null && replayUnits != null) {
                        replayUnits.add(new ReplayUnit(pendingBytes, pendingPts));
                        replayBytes += size;
                    }
                }
                try {
                    MediaCodec.LinearBlock block = MediaCodec.LinearBlock.obtain(Math.max(size, 64), codecNames);
                    try {
                        if (eos) {
                            codec.getQueueRequest(index)
                                    .setLinearBlock(block, 0, 0)
                                    .setFlags(EOS)
                                    .queue();
                        } else {
                            ByteBuffer buf = block.map();
                            buf.limit(size);
                            long pts;
                            if (pendingBytes != null) {
                                buf.put(pendingBytes);
                                pts = pendingPts;
                            } else {
                                pts = stream.putSample(buf);
                            }
                            codec.getQueueRequest(index)
                                    .setLinearBlock(block, 0, size)
                                    .setPresentationTimeUs(pts)
                                    .setFlags(0)
                                    .queue();
                        }
                    } finally {
                        block.recycle();
                    }
                } catch (RuntimeException e) {
                    if (reclaimed(e) || blockConfirmed) throw e;
                    Log.w(TAG, "Block submission failed before confirmation, falling back to ByteBuffer", e);
                    fallbackToImageDecoder(out, true);
                }
            } else if (eos) {
                codec.queueInputBuffer(index, 0, 0, 0, EOS);
            } else {
                long pts = pendingBytes != null ? pendingPts : stream.putSample(codec.getInputBuffer(index));
                ByteBuffer dst = codec.getInputBuffer(index);
                if (pendingBytes != null) dst.put(pendingBytes);
                codec.queueInputBuffer(index, 0, size, pts, 0);
            }
            if (!loggedReveal && prevRevealed > 0) {
                loggedReveal = true;
                Log.i(TAG, (stream.vp9 ? "VP9" : "AV1")
                        + " synthesized show_existing_frame for standalone invisible packet (sample "
                        + stream.submitted() + ", slot=" + stream.lastRevealSlot() + ")");
            }
            // 普通请求只短等第一帧，后续取已就绪的输出。EOS 必须排空延迟帧。
            // MediaCodec may allocate its output buffers at the first IDR.
            // In decode order there is no later input to wake a slow first-picture reader.
            // 息屏调度曾让按解码顺序输出的 AVC 超过 250 ms。上限留在客体 4 秒超时之内。
            boolean pipeline = (mac || surfaces) && stream.hevc && !decodeOrder && !eos;
            boolean waitLatest = decodeOrder || packetZeroDelay;
            long waitMs = waitLatest ? 1000 : stream.submitted() == 1 ? ((stream.vp9 || stream.av1) ? 500 : 250) : 18;
            long start = SystemClock.elapsedRealtime();
            long deadline = start + (eos ? 3000 : waitMs);
            long before = delivered;
            boolean tryAgain = false;
            while (!closed && !outputEos) {
                boolean wasBlock = blockModel;
                long now = SystemClock.elapsedRealtime();
                if (pipeline) {
                    if (delivered != before) break;
                    long waitUs = stream.hevcWaitUs(now - start, tryAgain);
                    if (waitUs < 0) break;
                    tryAgain = !receive(out, waitUs);
                    if (wasBlock && !blockModel) {
                        start = SystemClock.elapsedRealtime();
                        waitMs = decodeOrder ? 1000 : 250;
                        deadline = start + (eos ? 3000 : waitMs);
                        pipeline = mac && stream.hevc && !decodeOrder && !eos;
                        tryAgain = false;
                        continue;
                    }
                    // Avoid spinning on components returning before their timeout.
                    if (tryAgain && waitUs > 0 && SystemClock.elapsedRealtime() == now) SystemClock.sleep(1);
                    continue;
                }
                long left = deadline - now;
                if (left <= 0) break;
                boolean waiting = waitLatest ? stream.awaitingLatest() : delivered == before;
                long waitUs = eos ? 10000 : waiting ? left * 1000 : 0;
                boolean got = receive(out, waitUs);
                if (wasBlock && !blockModel) {
                    start = SystemClock.elapsedRealtime();
                    waitLatest = decodeOrder || packetZeroDelay;
                    waitMs = waitLatest ? 1000 : ((stream.vp9 || stream.av1) ? 500 : 250);
                    deadline = start + (eos ? 3000 : waitMs);
                    pipeline = (mac || surfaces) && stream.hevc && !decodeOrder && !eos;
                    tryAgain = false;
                    continue;
                }
                if (!got && !eos && !(waitLatest && waiting)) break;
            }
            if (closed) throw new IOException("Video link closed");
            if (!decodeOrder && !packetZeroDelay && !eos && (stream.vp9 || stream.av1)
                    && stream.submitted() == 1 && !stream.awaitingLatest()) {
                packetZeroDelay = true;
                Log.i(TAG, "Confirmed zero-delay output for " + (stream.vp9 ? "VP9" : "AV1"));
            }
            stream.checkReply(outputEos, waitLatest);
        }

        private void updateOutputFormat(MediaFormat format) {
            if (format == null) return;
            if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                int cr = format.getInteger(MediaFormat.KEY_COLOR_RANGE);
                decoderRange = cr == MediaFormat.COLOR_RANGE_FULL ? AvcProtocol.COLOR_RANGE_FULL
                        : cr == MediaFormat.COLOR_RANGE_LIMITED ? AvcProtocol.COLOR_RANGE_LIMITED
                        : AvcProtocol.COLOR_RANGE_UNKNOWN;
            } else {
                decoderRange = AvcProtocol.COLOR_RANGE_UNKNOWN;
            }
            if (!p010 && format.containsKey(MediaFormat.KEY_COLOR_FORMAT))
                semiPlanar = isSemiPlanar(format);
        }

        private boolean receive(DataOutputStream out, long waitUs) throws IOException, ErrnoException {
            if (blockModel) return receiveBlock(out, waitUs);
            int index = codec.dequeueOutputBuffer(info, waitUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                updateOutputFormat(codec.getOutputFormat());
                return true;
            }
            if (index < 0) return index != MediaCodec.INFO_TRY_AGAIN_LATER;
            outputEos = (info.flags & EOS) != 0;
            int tag;
            int rangeMode = AvcProtocol.rangeConversion(stream.keepFullRange, decoderRange);
            try {
                if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return true;
                if (stream.aerial && info.presentationTimeUs == 0) return true;
                tag = stream.takeTag(info.presentationTimeUs);
                try (Image image = codec.getOutputImage(index)) {
                    if (sendOrPack(out, tag, image, rangeMode)) {
                        delivered++;
                        return true;
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            stream.convertRange(pixels, rangeMode);
            int luma = stream.width * stream.height * (p010 ? 2 : 1);
            frames.write(out, tag, ByteBuffer.wrap(pixels, 0, luma),
                    ByteBuffer.wrap(pixels, luma, luma / 2), null);
            delivered++;
            return true;
        }

        private boolean receiveBlock(DataOutputStream out, long waitUs) throws IOException, ErrnoException {
            OutputSlot slot;
            try {
                slot = waitUs > 0 ? outputSlots.poll(waitUs, TimeUnit.MICROSECONDS) : outputSlots.poll();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for codec output");
            }
            if (slot == null) return false;
            if (slot.error != null) {
                if (!blockConfirmed && !reclaimed(slot.error)) {
                    fallbackToImageDecoder(out, true);
                    return true;
                }
                throw slot.error;
            }
            if (slot.index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                updateOutputFormat(slot.format);
                return true;
            }
            int index = slot.index;
            boolean needFallback = false;
            try {
                MediaCodec.OutputFrame frame = codec.getOutputFrame(index);
                int flags = frame.getFlags();
                outputEos = (flags & EOS) != 0;
                updateOutputFormat(frame.getFormat());
                if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return true;
                HardwareBuffer hb = frame.getHardwareBuffer();
                if (hb == null) {
                    if (!blockConfirmed && (!outputEos || (delivered == 0 && replayUnits != null && !replayUnits.isEmpty()))) {
                        needFallback = true;
                        return true;
                    }
                    if (outputEos) return true;
                    throw new IOException("Block model frame had no HardwareBuffer");
                }
                try (HardwareBuffer buf = hb) {
                    MediaFormat fmt = frame.getFormat();
                    int cropLeft = fmt != null && fmt.containsKey("crop-left") ? fmt.getInteger("crop-left") : 0;
                    int cropTop = fmt != null && fmt.containsKey("crop-top") ? fmt.getInteger("crop-top") : 0;
                    int cropRight = fmt != null && fmt.containsKey("crop-right") ? fmt.getInteger("crop-right") : stream.width - 1;
                    int cropBottom = fmt != null && fmt.containsKey("crop-bottom") ? fmt.getInteger("crop-bottom") : stream.height - 1;
                    boolean cropOk = cropRight - cropLeft + 1 == stream.width
                            && cropBottom - cropTop + 1 == stream.height
                            && ((cropLeft | cropTop) & 1) == 0 && cropLeft >= 0 && cropTop >= 0;
                    if (!blockConfirmed) {
                        if (!cropOk || !frames.canWriteHardwareBuffer(buf, cropLeft, cropTop)) {
                            needFallback = true;
                            return true;
                        }
                        blockConfirmed = true;
                        replayUnits = null;
                        replayBytes = 0;
                        replayEos = false;
                    } else if (!cropOk) {
                        throw new IOException("Unsupported block crop");
                    }
                    int tag = stream.takeTag(frame.getPresentationTimeUs());
                    int rangeMode = AvcProtocol.rangeConversion(stream.keepFullRange, decoderRange);
                    frames.writeHardwareBuffer(out, tag, buf, cropLeft, cropTop, rangeMode);
                    delivered++;
                    return true;
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
                if (needFallback) fallbackToImageDecoder(out, true);
            }
        }

        private boolean sendOrPack(DataOutputStream out, int tag, Image image, int rangeMode)
                throws IOException, ErrnoException {
            int expected = p010 ? ImageFormat.YCBCR_P010 : ImageFormat.YUV_420_888;
            if (image == null || image.getFormat() != expected) {
                if (p010) Log.w(TAG, "Decoder did not return readable P010");
                throw new IOException("Unexpected decoder image format");
            }
            Rect crop = image.getCropRect();
            if (crop.width() != stream.width || crop.height() != stream.height || ((crop.left | crop.top) & 1) != 0)
                throw new IOException("Unsupported crop");
            Image.Plane[] p = image.getPlanes();
            if (p.length != 3) throw new IOException("Expected three YUV plane views");
            ByteBuffer y = origin(p[0], crop.left, crop.top);
            ByteBuffer u = origin(p[1], crop.left / 2, crop.top / 2);
            ByteBuffer v = origin(p[2], crop.left / 2, crop.top / 2);
            boolean nativePlanes = DisplayLink.LOADED && frames.width == stream.width
                    && y.isDirect() && u.isDirect() && v.isDirect();
            if (p010) {
                if (p[0].getPixelStride() != 2 || p[1].getPixelStride() != 4 || p[2].getPixelStride() != 4)
                    throw new IOException("Bad P010 pixel strides");
                if (nativePlanes) {
                    frames.write(out, tag, y, u, v, p, rangeMode);
                    return true;
                }
                if (pixels == null) pixels = new byte[stream.width * stream.height * 3];
                stream.packP010(pixels, y, p[0].getRowStride(), u, p[1].getRowStride(), v, p[2].getRowStride());
                return false;
            }
            boolean nv12 = semiPlanar && p[0].getPixelStride() == 1
                    && CameraYuv.isInterleavedNv12(u, p[1].getRowStride(), p[1].getPixelStride(),
                            v, p[2].getRowStride(), p[2].getPixelStride(), stream.width, stream.height, DisplayLink.LOADED);
            // Send tight, matching-range NV12 directly before releasing the Image.
            // The Cb view can end one byte before the last interleaved Cr.
            int row = stream.width, luma = row * stream.height, chroma = luma / 2;
            if (nv12 && rangeMode == AvcProtocol.RANGE_COPY && p[0].getRowStride() == row
                    && p[1].getRowStride() == row && p[2].getRowStride() == row && y.remaining() >= luma
                    && u.remaining() >= chroma - 1 && v.remaining() >= chroma - 1) {
                y.limit(y.position() + luma);
                u.limit(u.position() + chroma - 1);
                v.limit(v.position() + chroma - 1);
                frames.write(out, tag, y, u, v);
                return true;
            }
            if (nv12 && nativePlanes) {
                frames.write(out, tag, y, u, v, p, rangeMode);
                return true;
            }
            if (pixels == null) pixels = new byte[luma + chroma];
            if (nv12) {
                packer.copyNv12Direct(pixels, 0, y, p[0].getRowStride(),
                        u, p[1].getRowStride(), v, p[2].getRowStride());
                return false;
            }
            packer.copy(pixels, 0, y, p[0].getRowStride(), p[0].getPixelStride(),
                    u, p[1].getRowStride(), p[1].getPixelStride(),
                    v, p[2].getRowStride(), p[2].getPixelStride());
            return false;
        }

        private ByteBuffer origin(Image.Plane plane, int x, int y) {
            ByteBuffer data = plane.getBuffer();
            data.position(data.position() + y * plane.getRowStride() + x * plane.getPixelStride());
            return data;
        }
    }
}
