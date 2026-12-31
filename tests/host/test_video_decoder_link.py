# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify VideoDecoderLink lifecycle, block-model fallback, range negotiation, and filtering."""

from pathlib import Path
import subprocess
import tempfile
import unittest


PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"

PURE_SOURCES = [
    "AvcProtocol.java",
    "CameraYuv.java",
    "LocalSocketInput.java",
    "VideoDecoderLink.java",
]

STUBS = {
    "android.graphics.ImageFormat": "public static final int YUV_420_888 = 35, YCBCR_P010 = 54;",
    "android.graphics.Rect": """
        public int left, top, right, bottom;
        public Rect() {}
        public Rect(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }
        public int width() { return right - left; }
        public int height() { return bottom - top; }
    """,
    "android.media.Image": """
        implements AutoCloseable
        public static abstract class Plane {
            public abstract java.nio.ByteBuffer getBuffer();
            public abstract int getRowStride();
            public abstract int getPixelStride();
        }
        public int getWidth() { return 0; }
        public int getHeight() { return 0; }
        public int getFormat() { return 0; }
        public android.graphics.Rect getCropRect() { return new android.graphics.Rect(); }
        public Plane[] getPlanes() { return new Plane[0]; }
        public void close() {}
    """,
    "android.media.MediaFormat": """
        public static final String MIMETYPE_VIDEO_AVC = "video/avc";
        public static final String MIMETYPE_VIDEO_HEVC = "video/hevc";
        public static final String MIMETYPE_VIDEO_VP9 = "video/x-vnd.on2.vp9";
        public static final String MIMETYPE_VIDEO_AV1 = "video/av01";
        public static final String KEY_WIDTH = "w", KEY_HEIGHT = "h", KEY_STRIDE = "stride",
                KEY_SLICE_HEIGHT = "slice", KEY_COLOR_FORMAT = "fmt",
                KEY_LOW_LATENCY = "low", KEY_OPERATING_RATE = "rate",
                KEY_PRIORITY = "prio", KEY_MAX_INPUT_SIZE = "max";
        public static final String KEY_COLOR_STANDARD = "std", KEY_COLOR_RANGE = "range",
                KEY_COLOR_TRANSFER = "xfer", KEY_PROFILE = "profile", KEY_MIME = "mime";
        public static final int COLOR_RANGE_FULL = 1, COLOR_RANGE_LIMITED = 2;
        private final java.util.HashMap<String, Object> map = new java.util.HashMap<>();
        public MediaFormat() {}
        public MediaFormat(MediaFormat other) { map.putAll(other.map); }
        public static MediaFormat createVideoFormat(String m, int w, int h) {
            MediaFormat f = new MediaFormat();
            f.setString(KEY_MIME, m);
            f.setInteger(KEY_WIDTH, w);
            f.setInteger(KEY_HEIGHT, h);
            return f;
        }
        public void setInteger(String k, int v) { map.put(k, v); }
        public void setString(String k, String v) { map.put(k, v); }
        public String getString(String k) { Object v = map.get(k); return v instanceof String ? (String) v : ""; }
        public void setByteBuffer(String k, java.nio.ByteBuffer b) { map.put(k, b); }
        public int getInteger(String k) { Object v = map.get(k); return v instanceof Integer ? (Integer) v : 0; }
        public boolean containsKey(String k) { return map.containsKey(k); }
    """,
    "android.media.MediaCodecInfo": """
        public static class CodecProfileLevel {
            public static final int HEVCProfileMain10 = 2, HEVCProfileMain = 1,
                    VP9Profile2 = 4, VP9Profile0 = 1, AV1ProfileMain10 = 2, AV1ProfileMain8 = 1;
        }
        public static class CodecCapabilities {
            public static final int COLOR_FormatYUV420Flexible = 0x7f420888;
            public static final int COLOR_FormatYUV420Planar = 19;
            public static final int COLOR_FormatYUV420SemiPlanar = 21;
            public static final int COLOR_FormatYUVP010 = 54;
            public int[] colorFormats = new int[0];
            public boolean isFeatureSupported(String f) { return false; }
            public boolean isFormatSupported(MediaFormat f) { return true; }
            public static final String FEATURE_LowLatency = "low-latency";
        }
        public String name = "hw.decoder";
        public String[] types = new String[0];
        public CodecCapabilities caps = new CodecCapabilities();
        public boolean hardware = true;
        public boolean softwareOnly = false;
        public boolean isEncoder() { return false; }
        public boolean isAlias() { return false; }
        public boolean isSoftwareOnly() { return softwareOnly; }
        public boolean isHardwareAccelerated() { return hardware; }
        public String getName() { return name; }
        public String[] getSupportedTypes() { return types; }
        public CodecCapabilities getCapabilitiesForType(String t) { return caps; }
    """,
    "android.media.MediaCodecList": """
        public static final int REGULAR_CODECS = 0;
        public static volatile MediaCodecInfo[] infos = new MediaCodecInfo[0];
        public MediaCodecList(int kind) {}
        public MediaCodecInfo[] getCodecInfos() { return infos; }
    """,
    "android.hardware.HardwareBuffer": """
        implements AutoCloseable
        public volatile boolean closed;
        public void close() { closed = true; }
    """,
    "android.os.Looper": "public static class dummy {}",
    "android.os.HandlerThread": """
        public HandlerThread(String name) {}
        public void start() {}
        public Looper getLooper() { return new Looper(); }
        public boolean quitSafely() { return true; }
        public void join(long millis) throws InterruptedException {}
    """,
    "android.os.Handler": "public Handler(Looper looper) {}",
    "android.media.MediaCodec": """
        public static final int BUFFER_FLAG_END_OF_STREAM = 4, BUFFER_FLAG_CODEC_CONFIG = 2,
                BUFFER_FLAG_KEY_FRAME = 1, CONFIGURE_FLAG_USE_BLOCK_MODEL = 2;
        public static final int INFO_OUTPUT_FORMAT_CHANGED = -2, INFO_TRY_AGAIN_LATER = -1;
        public static volatile boolean mockActive;
        public static volatile boolean mockBlockHbNonNull;
        public static volatile boolean mockDeferBlockEvent;
        public static volatile boolean mockDeferBlockError;
        public static volatile boolean mockConfigureReclaimed;
        public static volatile boolean mockFailFirstBlockQueue;
        public static volatile MediaCodec deferredCodec;
        public static volatile long deferredPts;
        public static volatile int mockOutputRange = -1;
        public static volatile int releaseCount;
        public static void deliverDeferredBlockEvent() {
            MediaCodec mc = deferredCodec;
            if (mc == null || mc.cb == null) return;
            deferredCodec = null;
            if (mockDeferBlockError) {
                mc.cb.onError(mc, new CodecException());
            } else {
                BufferInfo bi = new BufferInfo();
                bi.set(0, 16, deferredPts, 0);
                mc.cb.onOutputBufferAvailable(mc, 0, bi);
            }
        }
        public static final java.util.List<Integer> configureFlags = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        public static final java.util.List<Long> blockQueuedPts = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        public static final java.util.List<Long> syncQueuedPts = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        public static volatile int resetCount;
        public static class CodecException extends RuntimeException {
            public static final int ERROR_RECLAIMED = 1101;
            private final int errorCode;
            public CodecException() { this(0); }
            public CodecException(int errorCode) { this.errorCode = errorCode; }
            public int getErrorCode() { return errorCode; }
        }
        public static class BufferInfo {
            public int offset, size, flags;
            public long presentationTimeUs;
            public void set(int o, int s, long pts, int f) {
                offset = o; size = s; presentationTimeUs = pts; flags = f;
            }
        }
        public static abstract class Callback {
            public abstract void onInputBufferAvailable(MediaCodec mc, int index);
            public abstract void onOutputBufferAvailable(MediaCodec mc, int index, BufferInfo info);
            public abstract void onError(MediaCodec mc, CodecException e);
            public abstract void onOutputFormatChanged(MediaCodec mc, MediaFormat format);
        }
        public static class LinearBlock {
            public static LinearBlock obtain(int capacity, String[] codecs) { return new LinearBlock(); }
            public java.nio.ByteBuffer map() { return java.nio.ByteBuffer.allocate(256); }
            public void recycle() {}
        }
        public static class QueueRequest {
            private final MediaCodec mc;
            private long pts;
            private int flags;
            QueueRequest(MediaCodec mc) { this.mc = mc; }
            public QueueRequest setLinearBlock(LinearBlock b, int o, int s) { return this; }
            public QueueRequest setPresentationTimeUs(long pts) { this.pts = pts; return this; }
            public QueueRequest setFlags(int f) { this.flags = f; return this; }
            public void queue() {
                if (mockFailFirstBlockQueue) {
                    mockFailFirstBlockQueue = false;
                    throw new RuntimeException("sync block queue failed");
                }
                if ((flags & BUFFER_FLAG_END_OF_STREAM) == 0) {
                    blockQueuedPts.add(pts);
                    if (mc.cb != null) {
                        if (mockDeferBlockEvent) {
                            deferredCodec = mc;
                            deferredPts = pts;
                            return;
                        }
                        BufferInfo bi = new BufferInfo();
                        bi.set(0, 16, pts, 0);
                        mc.cb.onOutputBufferAvailable(mc, 0, bi);
                        mc.cb.onInputBufferAvailable(mc, 0);
                    }
                } else if (mc.cb != null) {
                    BufferInfo bi = new BufferInfo();
                    bi.set(0, 0, 0, BUFFER_FLAG_END_OF_STREAM);
                    mc.cb.onOutputBufferAvailable(mc, 1, bi);
                }
            }
        }
        public static class OutputFrame {
            final int flags;
            final MediaFormat fmt;
            final android.hardware.HardwareBuffer hb;
            final long pts;
            OutputFrame(int flags, MediaFormat fmt, android.hardware.HardwareBuffer hb, long pts) {
                this.flags = flags; this.fmt = fmt; this.hb = hb; this.pts = pts;
            }
            public int getFlags() { return flags; }
            public MediaFormat getFormat() { return fmt; }
            public android.hardware.HardwareBuffer getHardwareBuffer() { return hb; }
            public long getPresentationTimeUs() { return pts; }
        }
        private Callback cb;
        public static volatile Callback lastCallback;
        public static volatile MediaCodec lastCodec;
        private boolean blockMode;
        private final java.util.ArrayDeque<Long> syncOut = new java.util.ArrayDeque<>();
        private boolean syncEos;
        private String name = "hw.decoder";
        public static MediaCodec createByCodecName(String n) throws java.io.IOException {
            MediaCodec mc = new MediaCodec();
            mc.name = n;
            lastCodec = mc;
            return mc;
        }
        public static MediaCodec createDecoderByType(String t) throws java.io.IOException { return new MediaCodec(); }
        public void setCallback(Callback cb) { this.cb = cb; }
        public void setCallback(Callback cb, android.os.Handler handler) { this.cb = cb; lastCallback = cb; }
        public void configure(MediaFormat f, Object s, Object c, int flags) {
            configureFlags.add(flags);
            if (mockConfigureReclaimed && (flags & CONFIGURE_FLAG_USE_BLOCK_MODEL) != 0) {
                throw new CodecException(CodecException.ERROR_RECLAIMED);
            }
            blockMode = (flags & CONFIGURE_FLAG_USE_BLOCK_MODEL) != 0;
        }
        public void start() {
            if (blockMode && cb != null) cb.onInputBufferAvailable(this, 0);
        }
        public void stop() {}
        public void flush() {}
        public void reset() { resetCount++; blockMode = false; syncOut.clear(); syncEos = false; }
        public void release() { releaseCount++; }
        public java.util.List<String> getSupportedVendorParameters() { return java.util.Collections.emptyList(); }
        public int dequeueInputBuffer(long t) { return mockActive && !blockMode ? 0 : -1; }
        public java.nio.ByteBuffer getInputBuffer(int i) { return java.nio.ByteBuffer.allocate(256); }
        public QueueRequest getQueueRequest(int i) { return new QueueRequest(this); }
        public void queueInputBuffer(int i, int o, int s, long pts, int f) {
            if ((f & BUFFER_FLAG_END_OF_STREAM) != 0) syncEos = true;
            else { syncQueuedPts.add(pts); syncOut.add(pts); }
        }
        public int dequeueOutputBuffer(BufferInfo info, long t) {
            if (!mockActive || blockMode) return INFO_TRY_AGAIN_LATER;
            if (!syncOut.isEmpty()) {
                info.set(0, 16, syncOut.poll(), 0);
                return 0;
            }
            if (syncEos) {
                syncEos = false;
                info.set(0, 0, 0, BUFFER_FLAG_END_OF_STREAM);
                return 1;
            }
            return INFO_TRY_AGAIN_LATER;
        }
        public OutputFrame getOutputFrame(int i) {
            MediaFormat fmt = new MediaFormat();
            if (mockOutputRange >= 0) fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, mockOutputRange);
            if (i == 1) return new OutputFrame(BUFFER_FLAG_END_OF_STREAM, fmt, null, 0);
            long pts = blockQueuedPts.isEmpty() ? 1000L : blockQueuedPts.get(blockQueuedPts.size() - 1);
            android.hardware.HardwareBuffer hb = mockBlockHbNonNull ? new android.hardware.HardwareBuffer() : null;
            return new OutputFrame(0, fmt, hb, pts);
        }
        public Image getOutputImage(int i) {
            return new Image() {
                private final java.nio.ByteBuffer y = java.nio.ByteBuffer.allocateDirect(320 * 192 * 2);
                private final java.nio.ByteBuffer u = java.nio.ByteBuffer.allocateDirect(320 * 96 * 2);
                private final java.nio.ByteBuffer v = java.nio.ByteBuffer.allocateDirect(320 * 96 * 2);
                @Override public int getFormat() { return android.graphics.ImageFormat.YCBCR_P010; }
                @Override public android.graphics.Rect getCropRect() { return new android.graphics.Rect(0, 0, 320, 192); }
                @Override public Plane[] getPlanes() {
                    return new Plane[]{
                        new Plane() { public java.nio.ByteBuffer getBuffer() { return y.duplicate(); } public int getRowStride() { return 640; } public int getPixelStride() { return 2; } },
                        new Plane() { public java.nio.ByteBuffer getBuffer() { return u.duplicate(); } public int getRowStride() { return 640; } public int getPixelStride() { return 4; } },
                        new Plane() { public java.nio.ByteBuffer getBuffer() { return v.duplicate(); } public int getRowStride() { return 640; } public int getPixelStride() { return 4; } },
                    };
                }
            };
        }
        public MediaFormat getOutputFormat() {
            MediaFormat fmt = new MediaFormat();
            if (mockOutputRange >= 0) fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, mockOutputRange);
            return fmt;
        }
        public String getName() { return name; }
        public void releaseOutputBuffer(int i, boolean render) {}
    """,
    "android.net.Credentials": "public int getUid() { return 1000; } public int getPid() { return 42; }",
    "android.net.LocalSocketAddress": """
        public enum Namespace { FILESYSTEM }
        public final String name;
        public LocalSocketAddress(String name, Namespace ns) { this.name = name; }
    """,
    "android.net.LocalSocket": """
        implements java.io.Closeable
        public static final int SOCKET_STREAM = 2;
        public static volatile LocalSocket lastCreated;
        public static volatile String bindTag = "v1";
        public final java.io.FileDescriptor fd = new java.io.FileDescriptor();
        public final java.util.concurrent.CountDownLatch closedLatch =
                new java.util.concurrent.CountDownLatch(1);
        public volatile int closeCount;
        public java.io.InputStream in = new java.io.ByteArrayInputStream(new byte[0]);
        public java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        public LocalSocket() {}
        public LocalSocket(int type) { lastCreated = this; }
        public void bind(LocalSocketAddress addr) throws java.io.IOException {
            java.io.File f = new java.io.File(addr.name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
                fos.write(bindTag.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        public java.io.FileDescriptor getFileDescriptor() { return fd; }
        public Credentials getPeerCredentials() throws java.io.IOException { return new Credentials(); }
        public void setSoTimeout(int ms) throws java.io.IOException {}
        public void setSendBufferSize(int n) throws java.io.IOException {}
        public void setReceiveBufferSize(int n) throws java.io.IOException {}
        public java.io.InputStream getInputStream() throws java.io.IOException { return in; }
        public java.io.OutputStream getOutputStream() throws java.io.IOException { return out; }
        public void close() throws java.io.IOException {
            ++closeCount;
            closedLatch.countDown();
        }
    """,
    "android.net.LocalServerSocket": """
        public static volatile LocalServerSocket lastCreated;
        public static final java.util.Map<java.io.FileDescriptor, LocalServerSocket> byFd =
                new java.util.concurrent.ConcurrentHashMap<>();
        public final java.io.FileDescriptor fd;
        public final java.util.concurrent.CountDownLatch inAccept =
                new java.util.concurrent.CountDownLatch(1);
        public final java.util.concurrent.CountDownLatch closedLatch =
                new java.util.concurrent.CountDownLatch(1);
        public volatile int closeCount;
        private boolean woken;
        public LocalServerSocket(java.io.FileDescriptor fd) throws java.io.IOException {
            this.fd = fd;
            byFd.put(fd, this);
            lastCreated = this;
        }
        public void wake() {
            synchronized (this) {
                woken = true;
                notifyAll();
            }
        }
        public LocalSocket accept() throws java.io.IOException {
            inAccept.countDown();
            synchronized (this) {
                while (!woken) {
                    try { wait(); }
                    catch (InterruptedException e) { throw new java.io.IOException("interrupted", e); }
                }
            }
            throw new java.io.IOException("shutdown");
        }
        public void close() throws java.io.IOException {
            ++closeCount;
            byFd.remove(fd, this);
            closedLatch.countDown();
        }
    """,
    "android.os.Build": """
        public static class VERSION { public static final int SDK_INT = 35; }
    """,
    "android.os.Process": "public static int myUid() { return 1000; }",
    "android.os.SystemClock": "public static long elapsedRealtime() { return 0L; } public static void sleep(long ms) {}",
    "android.system.OsConstants": """
        public static final int ENOENT = 2, SHUT_RDWR = 2, POLLIN = 1, EINTR = 4;
        public static boolean S_ISSOCK(int m) { return true; }
    """,
    "android.system.ErrnoException": """
        extends Exception
        public int errno = OsConstants.ENOENT;
    """,
    "android.system.StructPollfd": "public java.io.FileDescriptor fd; public short events, revents;",
    "android.system.StructStat": "public int st_mode, st_uid;",
    "android.system.Os": """
        public static StructStat lstat(String p) throws ErrnoException {
            if (!new java.io.File(p).exists()) throw new ErrnoException();
            StructStat st = new StructStat();
            st.st_mode = 1;
            st.st_uid = 1000;
            return st;
        }
        public static void shutdown(java.io.FileDescriptor fd, int how) throws ErrnoException {
            android.net.LocalServerSocket srv = android.net.LocalServerSocket.byFd.get(fd);
            if (srv != null) srv.wake();
        }
        public static volatile int pollResult = 0;
        public static int poll(StructPollfd[] fds, int timeout) throws ErrnoException { return pollResult; }
    """,
    "android.util.Log": """
        public static int i(String t, String s) { return 0; }
        public static int w(String t, String s) { System.err.println("W/" + t + ": " + s); return 0; }
        public static int w(String t, String s, Throwable e) { System.err.println("W/" + t + ": " + s + " " + e); return 0; }
    """,
    "dev.idroid.panel.DisplayLink": "static boolean LOADED = false;",
    "dev.idroid.panel.AerialDecoder": """
        implements java.io.Closeable
        android.media.MediaCodec codec;
        boolean semiPlanar;
        static AerialDecoder open(java.io.File dir, int pid) { return null; }
        int configure(AvcProtocol s) { return 0; }
        boolean trySubmit(AvcProtocol s) { return false; }
        void readAhead(AvcProtocol s) {}
        public void close() {}
    """,
    "dev.idroid.panel.VideoFrames": """
        implements java.io.Closeable
        static volatile boolean canPackResult = true;
        static final java.util.List<Integer> imageRangeModes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        static final java.util.List<Integer> blockRangeModes = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        static final java.util.List<Integer> writtenTags = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        int width, height;
        boolean direct;
        VideoFrames(Object s, Object in, AvcProtocol stream) {
            width = stream.width;
            height = stream.height;
        }
        boolean canWriteHardwareBuffer(android.hardware.HardwareBuffer hb, int cl, int ct) {
            return canPackResult;
        }
        void write(java.io.DataOutputStream out, int tag, java.nio.ByteBuffer y, java.nio.ByteBuffer uv, java.nio.ByteBuffer cr) throws java.io.IOException {
            writtenTags.add(tag);
            out.writeInt(tag);
        }
        void write(java.io.DataOutputStream out, int tag, java.nio.ByteBuffer y, java.nio.ByteBuffer uv, java.nio.ByteBuffer cr, android.media.Image.Plane[] raw, boolean fullRange) throws java.io.IOException {
            imageRangeModes.add(fullRange ? 1 : 0);
            writtenTags.add(tag);
            out.writeInt(tag);
        }
        void writeHardwareBuffer(java.io.DataOutputStream out, int tag, android.hardware.HardwareBuffer hb, int cl, int ct, boolean fullRange) throws java.io.IOException {
            blockRangeModes.add(fullRange ? 1 : 0);
            writtenTags.add(tag);
            out.writeInt(tag);
        }
        public void close() {}
    """,
}

DRIVER = """package dev.idroid.panel;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.Os;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class VideoDecoderLinkLifecycleTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    private static void appendUe(StringBuilder bits, int value) {
        int code = value + 1;
        int len = 31 - Integer.numberOfLeadingZeros(code);
        for (int i = 0; i < len; i++) bits.append('0');
        for (int i = len; i >= 0; i--) bits.append(((code >> i) & 1) != 0 ? '1' : '0');
    }

    private static byte[] buildHevcSps10(int w, int h, boolean fullRange) {
        StringBuilder bits = new StringBuilder("00000001");
        for (int i = 0; i < 96; i++) bits.append('0');
        appendUe(bits, 0); appendUe(bits, 1); appendUe(bits, w); appendUe(bits, h);
        bits.append('0'); appendUe(bits, 2); appendUe(bits, 2); appendUe(bits, 4);
        bits.append('0'); appendUe(bits, 1); appendUe(bits, 0); appendUe(bits, 0);
        for (int i = 0; i < 6; i++) appendUe(bits, 0);
        bits.append("0000"); appendUe(bits, 0); bits.append("0001001101");
        bits.append(fullRange ? '1' : '0'); bits.append("01");
        while (bits.length() % 8 != 0) bits.append('0');
        byte[] rbsp = new byte[bits.length() / 8];
        for (int i = 0; i < rbsp.length; i++) rbsp[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0x42); out.write(0x01);
        int zeros = 0;
        for (byte b : rbsp) {
            int v = b & 255;
            if (zeros == 2 && v <= 3) { out.write(0x03); zeros = 0; }
            out.write(v);
            zeros = v == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static byte[] buildHevcStream(int magic, int frames) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream dos = new java.io.DataOutputStream(bos);
        dos.writeInt(magic);
        dos.writeInt(320); dos.writeInt(192);
        byte[] vps = hex("40010c");
        byte[] sps = buildHevcSps10(320, 192, false);
        byte[] pps = hex("4401c172b46240");
        for (byte[] p : new byte[][]{vps, sps, pps}) { dos.writeInt(p.length); dos.write(p); }
        byte[] idr = hex("000000012601ab");
        for (int i = 1; i <= frames; i++) {
            dos.writeInt(idr.length); dos.writeInt(i); dos.write(idr);
        }
        dos.writeInt(0);
        return bos.toByteArray();
    }

    private static MediaCodecInfo hevcInfo() {
        MediaCodecInfo info = new MediaCodecInfo();
        info.name = "c2.test.hevc.decoder";
        info.types = new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC};
        info.caps.colorFormats = new int[]{
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010,
        };
        return info;
    }

    private static void resetMock() {
        VideoDecoderLink.clearBlockModelCacheForTest();
        DisplayLink.LOADED = true;
        Os.pollResult = 1;
        MediaCodec.mockActive = true;
        MediaCodec.mockBlockHbNonNull = false;
        MediaCodec.mockDeferBlockEvent = false;
        MediaCodec.mockDeferBlockError = false;
        MediaCodec.mockConfigureReclaimed = false;
        MediaCodec.mockFailFirstBlockQueue = false;
        MediaCodec.deferredCodec = null;
        MediaCodec.lastCallback = null;
        MediaCodec.lastCodec = null;
        MediaCodec.deferredPts = 0L;
        MediaCodec.mockOutputRange = -1;
        MediaCodec.configureFlags.clear();
        MediaCodec.blockQueuedPts.clear();
        MediaCodec.syncQueuedPts.clear();
        MediaCodec.resetCount = 0;
        MediaCodec.releaseCount = 0;
        VideoDecoderLink.maxReplayBytes = 16 * 1024 * 1024;
        VideoFrames.canPackResult = true;
        VideoFrames.imageRangeModes.clear();
        VideoFrames.blockRangeModes.clear();
        VideoFrames.writtenTags.clear();
        MediaCodecList.infos = new MediaCodecInfo[]{hevcInfo()};
    }

    private static byte[] runPeer(File sockFile, java.io.InputStream in) throws Exception {
        VideoDecoderLink link = new VideoDecoderLink(sockFile, false);
        LocalSocket peer = new LocalSocket();
        peer.in = in;
        Method m = VideoDecoderLink.class.getDeclaredMethod("servePeer", LocalSocket.class);
        m.setAccessible(true);
        m.invoke(link, peer);
        return peer.out.toByteArray();
    }

    private static byte[] runPeer(File sockFile, byte[] input) throws Exception {
        return runPeer(sockFile, new ByteArrayInputStream(input));
    }

    private static void testLifecycle(File sockFile) throws Exception {
        MediaCodecList.infos = new MediaCodecInfo[0];
        LocalSocket.bindTag = "old-boot";
        VideoDecoderLink oldLink = new VideoDecoderLink(sockFile, false, false, 1);
        oldLink.start();
        LocalServerSocket oldSrv = LocalServerSocket.lastCreated;
        LocalSocket oldSock = LocalSocket.lastCreated;
        check(oldSrv.inAccept.await(2, TimeUnit.SECONDS), "oldLink entered accept()");

        LocalSocket.bindTag = "new-boot";
        VideoDecoderLink newLink = new VideoDecoderLink(sockFile, false, false, 1);
        newLink.start();
        LocalServerSocket newSrv = LocalServerSocket.lastCreated;
        LocalSocket newSock = LocalSocket.lastCreated;
        check(newSrv.inAccept.await(2, TimeUnit.SECONDS), "newLink entered accept()");

        oldLink.close();
        check(oldSrv.closedLatch.await(2, TimeUnit.SECONDS), "oldSrv closed");
        check(oldSock.closedLatch.await(2, TimeUnit.SECONDS), "oldSock closed");
        check(sockFile.exists(), "replacement avc.sock survived oldLink.close()");
        String tag = new String(Files.readAllBytes(sockFile.toPath()), StandardCharsets.UTF_8);
        check("new-boot".equals(tag), "avc.sock still belongs to replacement link: " + tag);

        newLink.close();
        check(newSrv.closedLatch.await(2, TimeUnit.SECONDS), "newSrv closed");
        check(newSock.closedLatch.await(2, TimeUnit.SECONDS), "newSock closed");
    }

    private static void testBlockFallbackAndCache(File home, boolean nonNullUnreadable) throws Exception {
        resetMock();
        MediaCodec.mockBlockHbNonNull = nonNullUnreadable;
        VideoFrames.canPackResult = !nonNullUnreadable;
        File sockFile = new File(home, "avc.sock");
        byte[] req = buildHevcStream(0x49485631, 1);
        byte[] resp = runPeer(sockFile, req);
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
        int avail = din.readUnsignedByte();
        int status = din.readInt();
        int tag = din.readInt();
        check((avail & AvcProtocol.HEVC) != 0, "HEVC admitted");
        check(status == 10, "HEVC Main 10 negotiated status 10, got " + status);
        check(tag == 1, "replayed Image frame delivered with original tag 1, got " + tag);
        check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL, 0)),
              "expected block->sync fallback configure sequence, got " + MediaCodec.configureFlags);
        check(MediaCodec.resetCount == 1, "codec reset once on fallback");
        check(MediaCodec.syncQueuedPts.equals(Arrays.asList(1000L)), "replayed exact PTS on Image decoder");
        check(VideoFrames.blockRangeModes.isEmpty(), "no HardwareBuffer written before validation");
        check(VideoFrames.imageRangeModes.size() == 1, "Image frame written");

        // Second session remembers incompatible codec and skips block model directly.
        MediaCodec.configureFlags.clear();
        MediaCodec.resetCount = 0;
        VideoFrames.writtenTags.clear();
        byte[] resp2 = runPeer(sockFile, req);
        DataInputStream din2 = new DataInputStream(new ByteArrayInputStream(resp2));
        din2.readUnsignedByte();
        check(din2.readInt() == 10 && din2.readInt() == 1, "second session delivered frame 1");
        check(MediaCodec.configureFlags.equals(Arrays.asList(0)),
              "second session skipped cached incompatible block model, got " + MediaCodec.configureFlags);
        check(MediaCodec.resetCount == 0, "second session needed no reset");
    }

    private static void testLateCallbackAfterFallbackNoNpe(File home) throws Exception {
        resetMock();
        MediaCodec.mockBlockHbNonNull = true;
        VideoFrames.canPackResult = false;
        File sockFile = new File(home, "avc.sock");
        byte[] resp = runPeer(sockFile, buildHevcStream(0x49485631, 1));
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
        din.readUnsignedByte();
        check(din.readInt() == 10 && din.readInt() == 1, "fallback delivered frame 1");
        MediaCodec.Callback staleCb = MediaCodec.lastCallback;
        MediaCodec staleMc = MediaCodec.lastCodec;
        check(staleCb != null && staleMc != null, "captured block-model callback");
        // Simulate late callbacks arriving on a binder/callback thread after fallback cleared fields.
        staleCb.onInputBufferAvailable(staleMc, 7);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        bi.set(0, 16, 9000L, 0);
        staleCb.onOutputBufferAvailable(staleMc, 8, bi);
        staleCb.onOutputFormatChanged(staleMc, new MediaFormat());
        staleCb.onError(staleMc, new MediaCodec.CodecException());
    }

    private static void testBlockSuccess(File home) throws Exception {
        resetMock();
        MediaCodec.mockBlockHbNonNull = true;
        MediaCodec.mockOutputRange = MediaFormat.COLOR_RANGE_FULL;
        VideoFrames.canPackResult = true;
        File sockFile = new File(home, "avc.sock");
        byte[] resp = runPeer(sockFile, buildHevcStream(0x49485631, 1));
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
        din.readUnsignedByte();
        check(din.readInt() == 10, "HEVC Main 10 -> status 10");
        check(din.readInt() == 1, "block frame tag 1");
        check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL)),
              "stayed in block mode");
        check(VideoFrames.blockRangeModes.equals(Arrays.asList(1)),
              "full decoder output flagged for video-range scaling");
    }

    private static void testFallbackWhileWaitingForInput(File home, boolean viaError) throws Exception {
        resetMock();
        MediaCodec.mockDeferBlockEvent = true;
        MediaCodec.mockDeferBlockError = viaError;
        MediaCodec.mockBlockHbNonNull = true;
        VideoFrames.canPackResult = false;
        File sockFile = new File(home, "avc.sock");
        byte[] req = buildHevcStream(0x49485631, 2);
        // Trigger the deferred block output/error once sample 2's bytes have been consumed,
        // while inputIds is empty so fallback runs inside dequeueInput()'s receive(out, 0) poll.
        final int triggerAt = req.length - 4; // right before the EOS zero word
        java.io.InputStream triggerIn = new java.io.InputStream() {
            private final ByteArrayInputStream delegate = new ByteArrayInputStream(req);
            private int consumed;
            private boolean fired;
            private void maybeFire() {
                if (!fired && consumed >= triggerAt) {
                    fired = true;
                    MediaCodec.deliverDeferredBlockEvent();
                }
            }
            @Override public int read() {
                int b = delegate.read();
                if (b >= 0) { consumed++; maybeFire(); }
                return b;
            }
            @Override public int read(byte[] buf, int off, int len) {
                int n = delegate.read(buf, off, len);
                if (n > 0) { consumed += n; maybeFire(); }
                return n;
            }
        };
        byte[] resp = runPeer(sockFile, triggerIn);
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
        din.readUnsignedByte();
        check(din.readInt() == 10, "starvation fallback status 10");
        List<Integer> respTags = new ArrayList<>();
        while (din.available() >= 4) {
            int t = din.readInt();
            if (t != 0) respTags.add(t);
        }
        check(respTags.equals(Arrays.asList(1, 2)),
              "expected both frames delivered once (viaError=" + viaError + "), got " + respTags);
        check(VideoFrames.writtenTags.equals(Arrays.asList(1, 2)),
              "expected writtenTags [1, 2] (viaError=" + viaError + "), got " + VideoFrames.writtenTags);
        check(MediaCodec.syncQueuedPts.equals(Arrays.asList(1000L, 2000L)),
              "expected exact single submission per PTS (viaError=" + viaError + "), got " + MediaCodec.syncQueuedPts);
        check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL, 0)),
              "expected block->sync configure sequence (viaError=" + viaError + "), got " + MediaCodec.configureFlags);
        check(MediaCodec.resetCount == 1, "expected single codec reset (viaError=" + viaError + ")");
    }

    private static void testBlockSyncSubmitFailureReplaysOnImage(File home) throws Exception {
        resetMock();
        MediaCodec.mockFailFirstBlockQueue = true;
        File sockFile = new File(home, "avc.sock");
        byte[] resp = runPeer(sockFile, buildHevcStream(0x49485631, 2));
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
        din.readUnsignedByte();
        check(din.readInt() == 10, "sync submit failure fallback status 10");
        List<Integer> respTags = new ArrayList<>();
        while (din.available() >= 4) {
            int t = din.readInt();
            if (t != 0) respTags.add(t);
        }
        check(respTags.equals(Arrays.asList(1, 2)), "sync submit failure replays both frames once, got " + respTags);
        check(MediaCodec.syncQueuedPts.equals(Arrays.asList(1000L, 2000L)),
              "expected [1000, 2000] on Image decoder, got " + MediaCodec.syncQueuedPts);
        check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL, 0)),
              "expected block->sync configure sequence, got " + MediaCodec.configureFlags);
        check(MediaCodec.resetCount == 1, "expected single codec reset");
        // Second session skips block mode because genuine submission failure is cached.
        MediaCodec.configureFlags.clear();
        runPeer(sockFile, buildHevcStream(0x49485631, 1));
        check(MediaCodec.configureFlags.equals(Arrays.asList(0)),
              "expected cached skip of block mode on second session, got " + MediaCodec.configureFlags);
    }

    private static void testReplayBudgetExhaustionDoesNotCacheCodec(File home) throws Exception {
        resetMock();
        MediaCodec.mockDeferBlockEvent = true;
        File sockFile = new File(home, "avc.sock");
        try {
            VideoDecoderLink.maxReplayBytes = 8; // smaller than 2 IDR samples (7 bytes each)
            byte[] resp = runPeer(sockFile, buildHevcStream(0x49485631, 2));
            DataInputStream din = new DataInputStream(new ByteArrayInputStream(resp));
            din.readUnsignedByte();
            check(din.readInt() == 10, "budget exhaustion fallback status 10");
            List<Integer> respTags = new ArrayList<>();
            while (din.available() >= 4) {
                int t = din.readInt();
                if (t != 0) respTags.add(t);
            }
            check(respTags.equals(Arrays.asList(1, 2)), "budget exhaustion delivers both frames, got " + respTags);
            check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL, 0)),
                  "expected block->sync fallback on budget exhaustion, got " + MediaCodec.configureFlags);
        } finally {
            VideoDecoderLink.maxReplayBytes = 16 * 1024 * 1024;
        }
        // Subsequent small stream MUST still attempt block mode (not cached unsupported).
        MediaCodec.mockDeferBlockEvent = false;
        MediaCodec.mockBlockHbNonNull = true;
        MediaCodec.configureFlags.clear();
        runPeer(sockFile, buildHevcStream(0x49485631, 1));
        check(!MediaCodec.configureFlags.isEmpty()
              && MediaCodec.configureFlags.get(0) == MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL,
              "budget exhaustion must not disable block mode globally, got " + MediaCodec.configureFlags);
    }

    private static void testBlockConfigureReclaimedRethrowsWithoutReset(File home) throws Exception {
        resetMock();
        MediaCodec.mockConfigureReclaimed = true;
        File sockFile = new File(home, "avc.sock");
        runPeer(sockFile, buildHevcStream(0x49485631, 1));
        check(MediaCodec.configureFlags.equals(Arrays.asList(MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL)),
              "reclaimed configure must not retry sync, got " + MediaCodec.configureFlags);
        check(MediaCodec.resetCount == 0, "reclaimed codec must not be reset, got " + MediaCodec.resetCount);
        check(MediaCodec.releaseCount == 1, "reclaimed codec must be released, got " + MediaCodec.releaseCount);
        // Subsequent session must still attempt block mode (reclamation is not cached).
        MediaCodec.mockConfigureReclaimed = false;
        MediaCodec.mockBlockHbNonNull = true;
        MediaCodec.configureFlags.clear();
        runPeer(sockFile, buildHevcStream(0x49485631, 1));
        check(!MediaCodec.configureFlags.isEmpty()
              && MediaCodec.configureFlags.get(0) == MediaCodec.CONFIGURE_FLAG_USE_BLOCK_MODEL,
              "reclaimed codec must not be cached unsupported, got " + MediaCodec.configureFlags);
    }

    public static void main(String[] args) throws Exception {
        File home = new File(args[0]);
        File sockFile = new File(home, "avc.sock");
        testLifecycle(sockFile);
        testBlockFallbackAndCache(home, false);
        testBlockFallbackAndCache(home, true);
        testLateCallbackAfterFallbackNoNpe(home);
        testBlockSuccess(home);
        testFallbackWhileWaitingForInput(home, false);
        testFallbackWhileWaitingForInput(home, true);
        testBlockSyncSubmitFailureReplaysOnImage(home);
        testReplayBudgetExhaustionDoesNotCacheCodec(home);
        testBlockConfigureReclaimedRethrowsWithoutReset(home);
    }
}
"""


def write_stub(root: Path, fqcn: str, body: str) -> None:
    parts = fqcn.split(".")
    pkg = ".".join(parts[:-1])
    cls = parts[-1]
    stripped = body.strip()
    header = f"public class {cls}"
    if stripped.startswith("extends ") or stripped.startswith("implements "):
        first, *rest = stripped.split("\n", 1)
        header = f"{header} {first.strip()}"
        stripped = rest[0].strip() if rest else ""
    out = root / Path(*parts[:-1]) / f"{cls}.java"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(f"package {pkg};\n{header} {{\n{stripped}\n}}\n", encoding="utf-8")


class VideoDecoderLinkLifecycleTest(unittest.TestCase):
    def test_close_preserves_replacement_socket(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "src"
            out = root / "out"
            home = root / "home"
            out.mkdir()
            home.mkdir()
            for fqcn, body in STUBS.items():
                write_stub(src, fqcn, body)
            driver = src / "dev/idroid/panel/VideoDecoderLinkLifecycleTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(DRIVER, encoding="utf-8")
            java_files = [str(p) for p in src.rglob("*.java")]
            java_files.extend(str(PANEL / name) for name in PURE_SOURCES)
            comp = subprocess.run(
                ["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(out), *java_files],
                capture_output=True,
                text=True,
            )
            self.assertEqual(comp.returncode, 0, comp.stdout + comp.stderr)
            run = subprocess.run(
                ["java", "-cp", str(out), "dev.idroid.panel.VideoDecoderLinkLifecycleTest", str(home)],
                capture_output=True,
                text=True,
                timeout=15,
            )
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)


if __name__ == "__main__":
    unittest.main()
