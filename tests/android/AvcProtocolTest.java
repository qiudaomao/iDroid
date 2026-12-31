// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Video packet framing, levels and decoder bookkeeping. No Android runtime or hardware required. */
public final class AvcProtocolTest {
    private static final byte[] IDR = {0, 0, 0, 1, 0x65, 9};
    private static final byte[] SLICE = {0, 0, 1, 0x41, 8};

    private static ByteBuffer header() {
        return ByteBuffer.allocate(1024).putInt(0x49415631).putInt(320).putInt(192)
                .putInt(2).putShort((short) 0x6742).putInt(2).putShort((short) 0x6801);
    }

    private static AvcProtocol open(ByteBuffer data) throws IOException {
        return open(data, false);
    }

    private static AvcProtocol open(ByteBuffer data, boolean aerialReady) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data.array(), 0, data.position()));
        return new AvcProtocol(in, in.readInt(), aerialReady);
    }

    private static void sample(ByteBuffer data, int tag, byte[] unit) {
        data.putInt(unit.length).putInt(tag).put(unit);
    }

    private static void submit(AvcProtocol stream, int tag, byte[] expected) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(expected.length);
        if (stream.readSample() != expected.length || stream.putSample(bytes) != tag * 1000L ||
                !Arrays.equals(bytes.array(), expected)) throw new AssertionError("sample " + tag);
    }

    private interface Operation { void run() throws IOException; }

    // Distinguish a rejected length from reading past the end of a short test packet.
    private static void reject(String name, Class<? extends IOException> type, Operation operation) {
        try {
            operation.run();
            throw new AssertionError("accepted " + name);
        } catch (IOException e) {
            if (e.getClass() != type) throw new AssertionError(name, e);
        }
    }

    private static int expectedRangeSample(int level, boolean ten, boolean uv, int rangeMode) {
        if (rangeMode == AvcProtocol.RANGE_COPY) return level;
        int max = ten ? 1023 : 255;
        int lo = ten ? 64 : 16;
        int span = (uv ? 224 : 219) * (ten ? 4 : 1);
        if (rangeMode == AvcProtocol.RANGE_FULL_TO_VIDEO) {
            return lo + (int) Math.round(level * span / (double) max);
        }
        if (level <= lo) return 0;
        if (level >= lo + span) return max;
        return ((level - lo) * max + span / 2) / span;
    }

    // A cropped frame with no trailing padding, separate last Cr samples, a
    // gap between output planes, and all possible input levels in each plane.
    private static void nativeFrame(boolean ten, int rangeMode, int pad) {
        nativeFrameSized(130, 64, ten, rangeMode, pad);
    }

    private static void nativeFrameSized(int w, int h, boolean ten, int rangeMode, int pad) {
        int step = ten ? 2 : 1, row = w * step;
        int ry = row + pad, ru = row + 2 * pad, rv = row + 3 * pad;
        int offset = row * h + 32, end = offset + row * h / 2;
        ByteBuffer y = ByteBuffer.allocateDirect(ry * (h - 1) + row);
        ByteBuffer u = ByteBuffer.allocateDirect(ru * (h / 2 - 1) + row - step);
        ByteBuffer v = ByteBuffer.allocateDirect(rv * (h / 2 - 1) + row - step);
        ByteBuffer dst = ByteBuffer.allocateDirect(end + 1);
        byte[] expected = new byte[end + 1];
        Arrays.fill(expected, (byte) 0x5a);
        dst.put(expected).clear();
        for (int line = 0; line < h + h / 2; line++) {
            boolean uv = line >= h;
            int r = uv ? line - h : line;
            for (int x = 0; x < w; x++) {
                int max = ten ? 1023 : 255;
                int level = (w * r + x) & max;
                int input = ten ? (level << 6) | (x & 63) : level;
                boolean last = uv && x == w - 1;
                ByteBuffer plane = !uv ? y : last ? v : u;
                int pos = r * (!uv ? ry : last ? rv : ru) + (last ? x - 1 : x) * step;
                plane.put(pos, (byte) input);
                if (ten) plane.put(pos + 1, (byte) (input >> 8));
                int scaled = expectedRangeSample(level, ten, uv, rangeMode);
                int value = rangeMode == AvcProtocol.RANGE_COPY ? input : ten ? scaled << 6 : scaled;
                int out = (uv ? offset : 0) + r * row + x * step;
                expected[out] = (byte) value;
                if (ten) expected[out + 1] = (byte) (value >> 8);
            }
        }
        if (!AvcProtocol.packNativeRange(dst, offset, y, ry, u, ru, v, rv, w, h, ten, rangeMode))
            throw new AssertionError("native pack rejected valid input mode=" + rangeMode);
        for (int i = 0; i < expected.length; i++)
            if (expected[i] != dst.get(i)) throw new AssertionError("packed byte " + i + " mode=" + rangeMode);
        for (ByteBuffer b : new ByteBuffer[]{dst, y, u, v}) {
            b.limit(b.capacity() - (b == dst ? 2 : 1));
            if (AvcProtocol.packNativeRange(dst.slice(), offset, y.slice(), ry, u.slice(), ru, v.slice(), rv,
                    w, h, ten, rangeMode)) throw new AssertionError("accepted short plane");
            b.clear();
        }
        if (AvcProtocol.packNativeRange(dst, offset, y, ry, u, ru, v, rv, w, h, ten, 3))
            throw new AssertionError("accepted invalid range mode");
    }

    private static void videoRange() throws IOException {
        AvcProtocol stream = open(header().putInt(4, 32).putInt(8, 32));
        int chroma = stream.width * stream.height;
        byte[] pixels = new byte[chroma * 3 / 2];
        // Exercise every input level in Y, Cb and Cr, including neutral chroma.
        for (int i = 0; i < chroma; i++) pixels[i] = (byte) i;
        for (int i = 0; i < 256; i++) {
            pixels[chroma + 2 * i] = (byte) i;
            pixels[chroma + 2 * i + 1] = (byte) (255 - i);
        }
        byte[] original = pixels.clone();
        stream.toVideoRange(pixels, false);
        if (!Arrays.equals(pixels, original)) throw new AssertionError("rescaled video range");
        stream.toVideoRange(pixels, true);
        for (int i = 0; i < pixels.length; i++) {
            int span = i < chroma ? 219 : 224;
            long expected = 16 + Math.round((original[i] & 255) * span / 255.0);
            if ((pixels[i] & 255) != expected) throw new AssertionError("420v level at " + i);
        }
        if (AvcProtocol.rangeConversion(false, AvcProtocol.COLOR_RANGE_UNKNOWN) != AvcProtocol.RANGE_COPY
                || AvcProtocol.rangeConversion(false, AvcProtocol.COLOR_RANGE_LIMITED) != AvcProtocol.RANGE_COPY
                || AvcProtocol.rangeConversion(false, AvcProtocol.COLOR_RANGE_FULL) != AvcProtocol.RANGE_FULL_TO_VIDEO
                || AvcProtocol.rangeConversion(true, AvcProtocol.COLOR_RANGE_UNKNOWN) != AvcProtocol.RANGE_COPY
                || AvcProtocol.rangeConversion(true, AvcProtocol.COLOR_RANGE_FULL) != AvcProtocol.RANGE_COPY
                || AvcProtocol.rangeConversion(true, AvcProtocol.COLOR_RANGE_LIMITED) != AvcProtocol.RANGE_VIDEO_TO_FULL)
            throw new AssertionError("rangeConversion matrix");
        byte[] lim8 = original.clone();
        stream.convertRange(lim8, AvcProtocol.RANGE_VIDEO_TO_FULL);
        for (int i = 0; i < lim8.length; i++) {
            int expected = expectedRangeSample(original[i] & 255, false, i >= chroma, AvcProtocol.RANGE_VIDEO_TO_FULL);
            if ((lim8[i] & 255) != expected) throw new AssertionError("420f level at " + i);
        }
        if ((lim8[16] & 255) != 0 || (lim8[235] & 255) != 255 || (lim8[0] & 255) != 0 || (lim8[255] & 255) != 255
                || (lim8[chroma + 2 * 128] & 255) != 128 || (lim8[chroma + 2 * 240] & 255) != 255)
            throw new AssertionError("420f anchors");
        AvcProtocol stream10 = open(hevc(SPS10));
        int luma10 = stream10.width * stream10.height;
        byte[] lim10 = new byte[luma10 * 3];
        ByteBuffer w10 = ByteBuffer.wrap(lim10).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < luma10; i++) w10.putShort(2 * i, (short) ((i & 1023) << 6));
        for (int i = 0; i < luma10 / 2; i++) w10.putShort(2 * luma10 + 2 * i, (short) ((i & 1023) << 6));
        stream10.convertRange(lim10, AvcProtocol.RANGE_VIDEO_TO_FULL);
        for (int i = 0; i < luma10; i++) {
            int got = (w10.getShort(2 * i) & 0xffff) >> 6;
            int exp = expectedRangeSample(i & 1023, true, false, AvcProtocol.RANGE_VIDEO_TO_FULL);
            if (got != exp) throw new AssertionError("xf20 luma at " + i);
        }
        for (int i = 0; i < luma10 / 2; i++) {
            int got = (w10.getShort(2 * luma10 + 2 * i) & 0xffff) >> 6;
            int exp = expectedRangeSample(i & 1023, true, true, AvcProtocol.RANGE_VIDEO_TO_FULL);
            if (got != exp) throw new AssertionError("xf20 chroma at " + i);
        }
        if (((w10.getShort(2 * 64) & 0xffff) >> 6) != 0
                || ((w10.getShort(2 * 940) & 0xffff) >> 6) != 1023
                || ((w10.getShort(2 * luma10 + 2 * 512) & 0xffff) >> 6) != 512
                || ((w10.getShort(2 * luma10 + 2 * 960) & 0xffff) >> 6) != 1023)
            throw new AssertionError("xf20 anchors");
    }

    // x265 testsrc2 at 322x194: coded dimensions include a conformance window.
    private static final String SPS8 = "42010101600000030090000003000003003ca00a480c9c926595924932bc05a02000000300200000030321";
    private static final String SPS10 = "42010102200000030090000003000003003ca00a480c9c9236595924932bc05a020000030002000003003210";

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    private static void encoderParameters() throws IOException {
        // libx264 Baseline, 320x192 black frame at 30 Hz. Preserve the SPS escape bytes.
        byte[] sps = hex("6742c00dd901419b0110000003001000000303c0f142a480"), pps = hex("68cb83cb20");
        byte[] first = concat(hex("00000001"), sps), second = concat(hex("000001"), pps);
        byte[][] expected = {sps, pps};
        ByteBuffer a = ByteBuffer.wrap(first), b = ByteBuffer.wrap(second);
        if (!Arrays.deepEquals(AvcProtocol.encoderParameterSets(a, b), expected) ||
                a.position() != 0 || b.position() != 0)
            throw new AssertionError("separate AVC parameter sets");

        // A read-only view with nonzero position and unrelated bytes outside its limits.
        byte[] both = concat(first, second, hex("0000"));
        ByteBuffer storage = ByteBuffer.allocateDirect(both.length + 2);
        storage.put((byte) 1).put(both).put((byte) 2);
        ByteBuffer view = storage.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
        view.limit(both.length + 1).position(1);
        ByteBuffer empty = ByteBuffer.wrap(second);
        empty.position(empty.limit());
        if (!Arrays.deepEquals(AvcProtocol.encoderParameterSets(view, null), expected) ||
                !Arrays.deepEquals(AvcProtocol.encoderParameterSets(view, empty), expected) ||
                view.position() != 1 || view.limit() != both.length + 1 || view.order() != ByteOrder.LITTLE_ENDIAN)
            throw new AssertionError("combined AVC configuration");

        // A packed buffer and a non-empty companion cannot describe a single pair.
        reject("extra PPS in csd-0", IOException.class, () -> AvcProtocol.encoderParameterSets(view, b));
        reject("extra SPS in csd-1", IOException.class, () -> AvcProtocol.encoderParameterSets(a, view));
        reject("two packed buffers", IOException.class, () -> AvcProtocol.encoderParameterSets(view, view));
        reject("missing AVC configuration", IOException.class, () -> AvcProtocol.encoderParameterSets(null, b));
        reject("missing AVC PPS", IOException.class, () -> AvcProtocol.encoderParameterSets(a, null));
        reject("reversed parameter sets", IOException.class, () -> AvcProtocol.encoderParameterSets(b, a));
        reject("truncated packed PPS", IOException.class, () ->
                AvcProtocol.encoderParameterSets(ByteBuffer.wrap(concat(first, hex("00000168"))), null));
        reject("extra packed PPS", IOException.class, () ->
                AvcProtocol.encoderParameterSets(ByteBuffer.wrap(concat(first, second, second)), null));
        for (String invalid : new String[]{"", "6764", "000001", "00000167", "000001e742",
                "0000016542", "0000016742000001", "00000167420000016742"})
            reject("AVC configuration " + invalid, IOException.class,
                    () -> AvcProtocol.encoderParameterSets(ByteBuffer.wrap(hex(invalid)), b));
        byte[] large = new byte[4 + 65536];
        large[3] = 1;
        large[4] = 0x67;
        Arrays.fill(large, 5, large.length, (byte) 0x55);
        ByteBuffer max = ByteBuffer.wrap(large, 0, large.length - 1);
        if (AvcProtocol.encoderParameterSets(max, b)[0].length != 65535)
            throw new AssertionError("maximum encoder SPS");
        reject("oversized encoder SPS", IOException.class,
                () -> AvcProtocol.encoderParameterSets(ByteBuffer.wrap(large), b));
    }

    private static ByteBuffer hevcSized(int magic, int w, int h, String sps) {
        ByteBuffer data = ByteBuffer.allocate(1024).putInt(magic).putInt(w).putInt(h);
        for (String nal : new String[]{"40010c", sps, "4401c172b46240"}) data.putInt(nal.length() / 2).put(hex(nal));
        return data;
    }

    private static void appendUe(StringBuilder bits, int value) {
        int code = value + 1;
        int len = 31 - Integer.numberOfLeadingZeros(code);
        for (int i = 0; i < len; i++) bits.append('0');
        for (int i = len; i >= 0; i--) bits.append(((code >> i) & 1) != 0 ? '1' : '0');
    }

    private static String buildMinimalHevcSps10(int w, int h, boolean fullRange) {
        StringBuilder bits = new StringBuilder();
        bits.append("00000000"); // vps=0, max_sub_layers=0, nesting=0
        for (int i = 0; i < 12; i++) bits.append("00000000"); // profile_tier_level (96 bits)
        appendUe(bits, 0); // sps_seq_parameter_set_id
        appendUe(bits, 1); // chroma_format_idc = 4:2:0
        appendUe(bits, w);
        appendUe(bits, h);
        bits.append('0'); // conformance_window_flag = 0
        appendUe(bits, 2); // bit_depth_luma_minus8 = 2 (10-bit)
        appendUe(bits, 2); // bit_depth_chroma_minus8 = 2 (10-bit)
        appendUe(bits, 4); // log2_max_pic_order_cnt_lsb_minus4
        bits.append('0'); // sps_sub_layer_ordering_info_present_flag
        appendUe(bits, 1); appendUe(bits, 0); appendUe(bits, 0);
        for (int i = 0; i < 6; i++) appendUe(bits, 0);
        bits.append('0'); // scaling_list_enabled_flag
        bits.append("00"); // amp, sao
        bits.append('0'); // pcm_enabled_flag
        appendUe(bits, 0); // num_short_term_ref_pic_sets
        bits.append('0'); // long_term_ref_pics_present_flag
        bits.append("00"); // temporal_mvp, strong_intra_smoothing
        bits.append('1'); // vui_parameters_present_flag
        bits.append('0'); // aspect_ratio_info_present_flag
        bits.append('0'); // overscan_info_present_flag
        bits.append('1'); // video_signal_type_present_flag
        bits.append("101"); // video_format = 5 (unspecified)
        bits.append(fullRange ? '1' : '0'); // video_full_range_flag
        bits.append('0'); // colour_description_present_flag
        bits.append('1'); // rbsp trailing stop bit
        while (bits.length() % 8 != 0) bits.append('0');
        byte[] rbsp = new byte[bits.length() / 8];
        for (int i = 0; i < rbsp.length; i++)
            rbsp[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
        StringBuilder hex = new StringBuilder("4201");
        int zeros = 0;
        for (byte b : rbsp) {
            int v = b & 255;
            if (zeros == 2 && v <= 3) {
                hex.append("03");
                zeros = 0;
            }
            hex.append(String.format("%02x", v));
            zeros = v == 0 ? zeros + 1 : 0;
        }
        return hex.toString();
    }

    private static ByteBuffer hevc(String sps) {
        return hevcSized(0x49485631, 322, 194, sps);
    }

    private static void hevc() throws IOException {
        byte[] idr = hex("000000012601ab");
        ByteBuffer data = hevc(SPS8);
        sample(data, 1, idr);
        AvcProtocol stream = open(data.putInt(0));
        byte[] config = hex("0000000140010c00000001" + SPS8 + "000000014401c172b46240");
        if (!stream.hevc || stream.tenBit || stream.keepFullRange
                || !stream.csd0.equals(ByteBuffer.wrap(config)))
            throw new AssertionError("HEVC Main configuration");
        AvcProtocol limitedWithFlag = open(hevc(SPS10).putInt(0, 0x49485631 | AvcProtocol.FULL_RANGE_FLAG));
        if (!limitedWithFlag.tenBit || limitedWithFlag.keepFullRange)
            throw new AssertionError("limited-range HEVC SPS flagged as full range");
        String fullSps = buildMinimalHevcSps10(320, 192, true);
        String limSps = buildMinimalHevcSps10(320, 192, false);
        AvcProtocol fullStream = open(hevcSized(0x49485631 | AvcProtocol.FULL_RANGE_FLAG, 320, 192, fullSps));
        if (!fullStream.tenBit || !fullStream.keepFullRange)
            throw new AssertionError("full-range HEVC VUI not detected");
        AvcProtocol legacyGuest = open(hevcSized(0x49485631, 320, 192, fullSps));
        if (!legacyGuest.tenBit || legacyGuest.keepFullRange)
            throw new AssertionError("full range enabled without guest capability bit");
        AvcProtocol limStream = open(hevcSized(0x49485631 | AvcProtocol.FULL_RANGE_FLAG, 320, 192, limSps));
        if (!limStream.tenBit || limStream.keepFullRange)
            throw new AssertionError("limited-range VUI flagged as full range");
        reject("full-range flag on AVC", IOException.class,
                () -> open(header().putInt(0, 0x49415631 | AvcProtocol.FULL_RANGE_FLAG)));
        reject("full-range flag on Aerial", IOException.class,
                () -> open(hevcSized(0x49485632 | AvcProtocol.FULL_RANGE_FLAG, 320, 192, fullSps), true));
        submit(stream, 1, idr);
        if (stream.readSample() != 0 || stream.takeTag(1000) != 1) throw new AssertionError("HEVC EOS");
        stream.checkReply(true, false);
        reject("wrong VPS", IOException.class, () -> open(hevc(SPS8).put(16, (byte) 0x42)));
        reject("bad HEVC temporal ID", IOException.class, () -> open(hevc(SPS8).put(17, (byte) 0)));
        reject("short SPS", IOException.class, () -> open(hevc("420101")));
        reject("bad SPS escape", IOException.class, () -> open(hevc(SPS8.replace("00000300", "00000304"))));
        reject("wrong HEVC dimensions", IOException.class, () -> open(hevc(SPS10).putInt(8, 192)));
        reject("4:2:2", IOException.class, () -> open(hevc("4201010408000003009d0800000300003cb00a480c9c93b6")));
        reject("12-bit", IOException.class, () -> open(hevc("420101040800000300998800000300003ca00a480c9c9214a5")));
        reject("short HEVC NAL", IOException.class, () -> open(hevc(SPS8).putInt(5).putInt(1).put(IDR)).readSample());
    }

    private static void hevcReplies() throws IOException {
        byte[] idr = hex("000000012601ab");
        ByteBuffer requests = hevc(SPS8);
        for (int tag = 1; tag <= 14; tag++) sample(requests, tag, idr);
        AvcProtocol stream = open(requests.putInt(0));

        // A one-at-a-time client. The codec reports TRY_AGAIN_LATER several
        // times before a picture becomes available, without another request.
        for (int tag = 1; tag <= 2; tag++) {
            submit(stream, tag, idr);
            long readyMs = tag == 1 ? 43 : 24;
            long now = 0;
            while (now < readyMs) {
                long waitUs = stream.hevcWaitUs(now, now != 0);
                if (waitUs < 1000) throw new AssertionError("premature empty HEVC reply");
                now += waitUs / 1000;
            }
            if (stream.takeTag(tag * 1000L) != tag || stream.hevcWaitUs(now, false) >= 0)
                throw new AssertionError("completed HEVC picture");
            stream.checkReply(false, false);
        }

        // Reordered stream. The first picture needs more input. Permit the
        // next request after the deadline, then fill the pipeline without
        // a per-sample wait until it reaches the lead limit.
        submit(stream, 3, idr);
        if (stream.hevcWaitUs(250, true) >= 0) throw new AssertionError("unbounded HEVC wait");
        for (int tag = 4; tag <= 13; tag++) {
            submit(stream, tag, idr);
            if (stream.hevcWaitUs(0, false) != 0 || stream.hevcWaitUs(0, true) >= 0)
                throw new AssertionError("HEVC pipeline stalled");
        }
        submit(stream, 14, idr);
        if (stream.hevcWaitUs(0, false) <= 0 || stream.hevcWaitUs(18, true) >= 0)
            throw new AssertionError("HEVC lead limit");
        if (stream.takeTag(4000) != 4 || stream.readSample() != 0) throw new AssertionError("HEVC drain");
        reject("missing HEVC pictures", IOException.class, () -> stream.checkReply(true, false));
        for (int tag = 3; tag <= 14; tag++) if (tag != 4) stream.takeTag(tag * 1000L);
        stream.checkReply(true, false);
    }

    private static void p010() throws IOException {
        AvcProtocol stream = open(hevc(SPS10));
        if (!stream.hevc || !stream.tenBit) throw new AssertionError("HEVC Main 10");
        int w = stream.width, h = stream.height, pitch = 2 * w + 28;
        int luma = w * h, start = 8, uv = start + pitch * h;
        ByteBuffer source = ByteBuffer.allocate(uv + (h / 2 - 1) * pitch + 2 * w).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < luma * 3 / 2; i++)
            source.putShort(start + (i / w) * pitch + (i % w) * 2, (short) (i << 6));
        ByteBuffer y = source.duplicate(), u = source.duplicate(), v = source.duplicate();
        y.position(start);
        u.position(uv);
        u.limit(source.capacity() - 2); // last Cr only accessible in its own view
        v.position(uv + 2);
        byte[] pixels = new byte[3 * luma];
        reject("short stride", IOException.class, () -> stream.packP010(pixels, y, 1, u, pitch, v, pitch));
        stream.packP010(pixels, y, pitch, u, pitch, v, pitch);
        ByteBuffer packed = ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN);
        for (boolean fullRange : new boolean[]{false, true}) {
            stream.toVideoRange(pixels, fullRange);
            for (int i = 0; i < pixels.length / 2; i++) {
                int level = i & 1023;
                if (fullRange) level = 64 + (int) Math.round(level * (i < luma ? 876 : 896) / 1023.0);
                if (packed.getShort(2 * i) != (short) (level << 6)) throw new AssertionError("x420 sample " + i);
            }
        }
    }

    private static ByteBuffer shortView(ByteBuffer plane) {
        ByteBuffer copy = plane.duplicate();
        copy.limit(copy.limit() - 1);
        return copy;
    }

    private static void croppedP010() throws IOException {
        AvcProtocol stream = open(hevc(SPS10));
        int row = stream.width * 2, h = stream.height, top = 4, left = 6;
        int yPitch = row + 32, uvPitch = row + 64;
        int yStart = top * yPitch + left * 2, uvStart = (top / 2) * uvPitch + (left / 2) * 4;
        ByteBuffer luma = ByteBuffer.allocateDirect(yStart + (h - 1) * yPitch + row);
        ByteBuffer chroma = ByteBuffer.allocateDirect(uvStart + (h / 2 - 1) * uvPitch + row);
        byte[] expected = new byte[row * (h + h / 2)];
        for (int i = 0; i < expected.length; i += 2) {
            expected[i] = (byte) (i << 5);
            expected[i + 1] = (byte) (i * 13 + i / row);
        }
        for (int i = 0; i < h; i++) {
            luma.position(yStart + i * yPitch);
            luma.put(expected, i * row, row);
        }
        for (int i = 0; i < h / 2; i++) {
            chroma.position(uvStart + i * uvPitch);
            chroma.put(expected, (h + i) * row, row);
        }
        // 模拟裁切后的只读平面。Cb 和 Cr 从同一交错行的不同偏移开始，末行没有填充。
        ByteBuffer y = luma.asReadOnlyBuffer(), u = chroma.asReadOnlyBuffer(), v = chroma.asReadOnlyBuffer();
        y.position(yStart);
        u.position(uvStart);
        u.limit(chroma.capacity() - 2);
        v.position(uvStart + 2);
        byte[] dst = new byte[expected.length];
        reject("short Y", IOException.class, () -> stream.packP010(dst, shortView(y), yPitch, u, uvPitch, v, uvPitch));
        reject("short Cb", IOException.class, () -> stream.packP010(dst, y, yPitch, shortView(u), uvPitch, v, uvPitch));
        reject("short Cr", IOException.class, () -> stream.packP010(dst, y, yPitch, u, uvPitch, shortView(v), uvPitch));
        stream.packP010(dst, y, yPitch, u, uvPitch, v, uvPitch);
        if (!Arrays.equals(dst, expected)) throw new AssertionError("cropped interleaved P010");
    }

    private static ByteBuffer packet(int magic, String record) {
        return ByteBuffer.allocate(256).putInt(magic | 0x80000000).putInt(1280).putInt(720)
                .putInt(record.length() / 2).put(hex(record));
    }

    private static void packets() throws IOException {
        int vp9 = 0x49565039, av1 = 0x49414f31;
        for (boolean vp : new boolean[]{true, false}) {
            for (boolean ten : new boolean[]{false, true}) {
                String config = vp ? (ten ? "01000000021fa20202010000" : "01000000001f820202010000")
                        : (ten ? "81054c00" : "81050c00");
                byte[] picture = hex(vp ? "82498342" : "12000a0160");
                ByteBuffer data = packet(vp ? vp9 : av1, config);
                sample(data, 1, picture);
                AvcProtocol stream = open(data.putInt(0));
                if (stream.vp9 != vp || stream.av1 == vp || stream.tenBit != ten || !stream.surfaces
                        || (vp ? stream.csd0 != null : !ByteBuffer.wrap(hex(config)).equals(stream.csd0)))
                    throw new AssertionError("Packet codec configuration");
                submit(stream, 1, picture);
                if (stream.takeTag(1000) != 1 || stream.readSample() != 0) throw new AssertionError("packet tag");
                stream.checkReply(true, false);
            }
        }
        reject("truncated vpcC", IOException.class, () -> open(packet(vp9, "01000000")));
        reject("VP9 4:4:4", IOException.class, () -> open(packet(vp9, "01000000011f860202010000")));
        reject("AV1 12-bit", IOException.class, () -> open(packet(av1, "81056c00")));
        reject("AV1 version", IOException.class, () -> open(packet(av1, "82050c00")));
        ByteBuffer invalid = packet(av1, "");
        sample(invalid, 1, new byte[]{(byte) 0x80});
        reject("invalid OBU", IOException.class, () -> open(invalid).readSample());
    }

    private static void aerial() throws IOException {
        ByteBuffer layers = ByteBuffer.wrap(hex("0000000140010c000001420109"));
        if (AvcProtocol.temporalLimit(layers, 240, 30) != 2
                || AvcProtocol.temporalLimit(layers, 240, 60) != 3) throw new AssertionError("temporal limit");
        reject("non-scalable Aerial", IOException.class,
                () -> AvcProtocol.temporalLimit(open(hevc(SPS10)).csd0, 240, 30));
        byte[] terminal = hex("000001460180000000012605aa");
        ByteBuffer copy = ByteBuffer.allocateDirect(terminal.length);
        copy.put(terminal);
        if (AvcProtocol.pictureHeader(ByteBuffer.wrap(terminal)) != 0x2605) throw new AssertionError("IDR");
        AvcProtocol.normalizeIdr(copy);
        copy.flip();
        if (!copy.equals(ByteBuffer.wrap(hex("000001460180000000012601aa"))))
            throw new AssertionError("decoder-only reference");
        ByteBuffer sets = hevc(SPS10);
        ByteBuffer data = ByteBuffer.allocate(512).putInt(0x49485632).putInt(322).putInt(194)
                .putInt(320).putInt(180).put(sets.array(), 12, sets.position() - 12);
        sample(data, 1, terminal);
        reject("IHV2 without admission", IOException.class, () -> open(data));
        reject("IHV1 after Aerial admission", IOException.class, () -> open(sets, true));
        AvcProtocol stream = open(data, true);
        stream.readSample();
        reject("mismatched Aerial prediction", IOException.class, () -> stream.matchSample(new byte[terminal.length]));
        if (stream.matchSample(terminal) != 1000 || stream.takeTag(1000) != 1)
            throw new AssertionError("matched sample");
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static void trailingNonVcl() throws IOException {
        byte[] sei = {0, 0, 0, 1, 0x06, 0x05, 0x04, 0x11, 0x22, 0x33, (byte) 0x80};
        byte[] filler = {0, 0, 0, 1, 0x0c, (byte) 0xff, (byte) 0x80};
        byte[] aud3 = {0, 0, 1, 0x09, 0x10};
        byte[] sps = {0, 0, 0, 1, 0x67, 0x42};

        // Leading SEI before IDR is legal per H.264 7.4.1.2.3 and must stay intact.
        byte[] leadingSei = concat(sei, IDR);
        // Trailing SEI after IDR (as seen in YouTube H.264 segments) must be stripped.
        byte[] trailingSei = concat(IDR, sei);
        // Multiple trailing non-VCL NALs (SEI + filler) and 3-byte start code AUD must be stripped.
        byte[] trailingMulti = concat(IDR, sei, filler);
        byte[] trailingAud3 = concat(IDR, aud3);
        // Multi-slice AU with SEI between two VCL slices must stay intact.
        byte[] midSei = concat(IDR, sei, IDR);
        // Non-suffix trailing SPS after SEI must not be truncated.
        byte[] trailingSps = concat(IDR, sei, sps);

        ByteBuffer data = header();
        sample(data, 1, leadingSei);
        sample(data, 2, trailingSei);
        sample(data, 3, trailingMulti);
        sample(data, 4, trailingAud3);
        sample(data, 5, midSei);
        sample(data, 6, trailingSps);
        AvcProtocol stream = open(data);

        submit(stream, 1, leadingSei);
        // For stripped samples, readSample() returns the truncated length and putSample() writes only the VCL prefix.
        if (stream.readSample() != IDR.length) throw new AssertionError("strip trailing SEI");
        ByteBuffer dst = ByteBuffer.allocate(IDR.length);
        if (stream.putSample(dst) != 2000 || !Arrays.equals(dst.array(), IDR))
            throw new AssertionError("trailing SEI payload");

        if (stream.readSample() != IDR.length) throw new AssertionError("strip trailing SEI+filler");
        dst = ByteBuffer.allocate(IDR.length);
        if (stream.putSample(dst) != 3000 || !Arrays.equals(dst.array(), IDR))
            throw new AssertionError("trailing SEI+filler payload");

        if (stream.readSample() != IDR.length) throw new AssertionError("strip 3-byte trailing AUD");
        dst = ByteBuffer.allocate(IDR.length);
        if (stream.putSample(dst) != 4000 || !Arrays.equals(dst.array(), IDR))
            throw new AssertionError("trailing AUD payload");

        submit(stream, 5, midSei);
        submit(stream, 6, trailingSps);

        // HEVC suffix SEI (NAL type 40) after VCL is legal per H.265 and must remain untouched.
        byte[] hevcIdr = hex("000000012601ab");
        byte[] hevcSuffixSei = hex("00000001500180");
        byte[] hevcSample = concat(hevcIdr, hevcSuffixSei);
        ByteBuffer hdata = hevc(SPS8);
        sample(hdata, 1, hevcSample);
        AvcProtocol hstream = open(hdata);
        submit(hstream, 1, hevcSample);
    }

    private static void flexibleInput() throws IOException {
        byte[] src = {1,2,3,4, 5,6,7,8, 9,10,11,12, 13,14,15,16, 17,18,19,20, 21,22,23,24};
        // Four visible rows in a six-row luma allocation. Chroma ends beyond
        // the packed 24 bytes, and the codec exposes only part of the buffer.
        ByteBuffer input = ByteBuffer.allocate(40);
        input.position(2).limit(34);
        int offset = input.position();
        int size = AvcProtocol.flexibleInputSize(input, src.length);
        ByteBuffer v = input.duplicate();
        v.position(offset + 6 * 4 + 1);
        AvcProtocol.copyPlane(src, 4, 4, 2, v, 4, 2);
        if (size != 32 || input.get(offset + size - 1) != 24)
            throw new AssertionError("queued range misses last padded chroma sample");
        ByteBuffer y = ByteBuffer.allocate(22);
        AvcProtocol.copyPlane(src, 4, 4, 0, y, 6, 1);
        if (y.get(4) != 0 || y.get(6) != 5 || y.get(21) != 16) throw new AssertionError("Y padding");
        for (int step : new int[]{1, 2}) {
            for (int plane = 1; plane <= 2; plane++) {
                ByteBuffer out = ByteBuffer.allocate(8);
                out.position(1);
                AvcProtocol.copyPlane(src, 4, 4, plane, out, 4, step);
                if (out.get(0) != 0 || out.get(1) != 16 + plane || out.get(1 + step) != 18 + plane
                        || out.get(5) != 20 + plane || out.get(5 + step) != 22 + plane)
                    throw new AssertionError("chroma plane " + plane);
            }
        }
        try {
            AvcProtocol.copyPlane(src, 4, 4, 2, ByteBuffer.allocate(6), 4, 2);
            throw new AssertionError("short chroma plane");
        } catch (IOException expected) {}
    }

    public static void main(String[] args) throws IOException {
        // AVC is independent. Main alone cannot guarantee Main 10 before the SPS arrives.
        int[] masks = {0x80, 0x81, 0x80, 0x81, 0x80, 0x81, 0x82, 0x83};
        for (int i = 0; i < masks.length; i++)
            if (AvcProtocol.admission((i & 1) != 0, (i & 2) != 0, (i & 4) != 0) != masks[i])
                throw new AssertionError("decoder admission " + i);
        flexibleInput();
        videoRange();
        encoderParameters();
        if (args.length == 1) {
            System.load(args[0]);
            for (boolean ten : new boolean[]{false, true})
                for (int mode : new int[]{AvcProtocol.RANGE_COPY, AvcProtocol.RANGE_FULL_TO_VIDEO,
                        AvcProtocol.RANGE_VIDEO_TO_FULL})
                    for (int pad : new int[]{0, 7}) nativeFrame(ten, mode, pad);
            // Exercise the 4-thread parallel packer (>= 2 MiB luma plane).
            nativeFrameSized(1280, 864, true, AvcProtocol.RANGE_COPY, 0);
            nativeFrameSized(1280, 864, true, AvcProtocol.RANGE_FULL_TO_VIDEO, 16);
            nativeFrameSized(1280, 864, true, AvcProtocol.RANGE_VIDEO_TO_FULL, 16);
        }
        hevc();
        hevcReplies();
        packets();
        aerial();
        p010();
        croppedP010();
        trailingNonVcl();
        ByteBuffer data = header();
        sample(data, 1, IDR);
        sample(data, 2, SLICE);
        sample(data, 3, SLICE);
        AvcProtocol stream = open(data.putInt(0));
        if (stream.width != 320 || stream.height != 192 ||
                !stream.sps.equals(ByteBuffer.wrap(new byte[]{0, 0, 0, 1, 0x67, 0x42})) ||
                !stream.pps.equals(ByteBuffer.wrap(new byte[]{0, 0, 0, 1, 0x68, 1})))
            throw new AssertionError("AVC configuration");
        submit(stream, 1, IDR);
        stream.checkReply(false, false); // presentation order may wait for more input
        reject("decode order timeout", IOException.class, () -> stream.checkReply(false, true));
        submit(stream, 2, SLICE);
        submit(stream, 3, SLICE);
        reject("early EOS", IOException.class, () -> stream.checkReply(true, false));
        reject("fractional tag", IOException.class, () -> stream.takeTag(1001));
        reject("unknown tag", IOException.class, () -> stream.takeTag(4000));
        if (stream.takeTag(1000) != 1 || !stream.awaitingLatest()) throw new AssertionError("late picture");
        reject("late output is not current", IOException.class, () -> stream.checkReply(false, true));
        if (stream.takeTag(3000) != 3 || stream.awaitingLatest()) throw new AssertionError("latest picture");
        stream.checkReply(false, true);
        reject("duplicate output", IOException.class, () -> stream.takeTag(3000));
        if (stream.readSample() != 0) throw new AssertionError("drain request");
        reject("missing EOS", IOException.class, () -> stream.checkReply(false, false));
        reject("missing frame", IOException.class, () -> stream.checkReply(true, true));
        if (stream.takeTag(2000) != 2) throw new AssertionError("delayed frame");
        stream.checkReply(true, true);
        reject("sample after drain", IOException.class, stream::readSample);

        reject("magic", IOException.class, () -> open(header().putInt(0, 0)));
        reject("odd width", IOException.class, () -> open(header().putInt(4, 319)));
        reject("odd height", IOException.class, () -> open(header().putInt(8, 193)));
        reject("huge width", IOException.class, () -> open(header().putInt(4, 1 << 30)));
        reject("long SPS", IOException.class, () -> open(header().putInt(12, 65536)));
        reject("wrong PPS", IOException.class, () -> open(header().put(22, (byte) 0x67)));
        reject("truncated PPS", EOFException.class, () -> open(header().putInt(18, 3)));
        reject("long sample", IOException.class, () -> open(header().putInt(4 * 1024 * 1024 + 1)).readSample());
        reject("unsigned size", IOException.class, () -> open(header().putInt(-1)).readSample());
        reject("truncated sample", EOFException.class, () -> open(header().putInt(5).putInt(1)).readSample());
        reject("wrong tag", IOException.class, () -> open(header().putInt(5).putInt(2)).readSample());
        reject("missing start code", IOException.class, () -> open(header().putInt(4).putInt(1).putInt(2)).readSample());
        ByteBuffer replay = header();
        sample(replay, 1, IDR);
        sample(replay, 1, SLICE);
        AvcProtocol repeated = open(replay);
        submit(repeated, 1, IDR);
        repeated.takeTag(1000);
        reject("reused input tag", IOException.class, repeated::readSample);

        ByteBuffer full = header();
        for (int i = 1; i <= 65; i++) sample(full, i, SLICE);
        AvcProtocol blocked = open(full);
        for (int i = 1; i <= 64; i++) submit(blocked, i, SLICE);
        reject("pending limit", IOException.class, () -> submit(blocked, 65, SLICE));
        if (AvcProtocol.clampBitrate(20_000_000, 1_000_000, 40_000_000) != 20_000_000
                || AvcProtocol.clampBitrate(108_000_000, 1_000_000, 40_000_000) != 40_000_000
                || AvcProtocol.clampBitrate(500, 1_000_000, 40_000_000) != 1_000_000
                || AvcProtocol.clampBitrate(1_000_000, 1_000_000, 40_000_000) != 1_000_000
                || AvcProtocol.clampBitrate(40_000_000, 1_000_000, 40_000_000) != 40_000_000
                || AvcProtocol.clampBitrate(20_000_000, 1_000_000, 0) != 20_000_000
                || AvcProtocol.clampBitrate(20_000_000, 50_000_000, 40_000_000) != 20_000_000) {
            throw new AssertionError("clampBitrate");
        }
        if (AvcProtocol.carPlayBitrate(800, 480) != 2_500_000
                || AvcProtocol.carPlayBitrate(1280, 720) != 3_686_400
                || AvcProtocol.carPlayBitrate(1440, 540) != 3_110_400
                || AvcProtocol.carPlayBitrate(1920, 720) != 5_500_000
                || AvcProtocol.carPlayBitrate(2560, 1440) != 5_500_000) {
            throw new AssertionError("carPlayBitrate");
        }
        if (AvcProtocol.nextCarPlayPtsUs(0L, 0L) != 1_000L
                || AvcProtocol.nextCarPlayPtsUs(1_000L, -5_000L) != 2_000L
                || AvcProtocol.nextCarPlayPtsUs(2_000L, 33_333L) != 35_333L
                || AvcProtocol.nextCarPlayPtsUs(35_333L, 2_000_000L) != 285_333L) {
            throw new AssertionError("nextCarPlayPtsUs");
        }
        // AV1 standalone invisible frame synthesis (AOM AV1 §5.5.1 / §5.9.2 / §7.20):
        // Test against real Las Vegas av1C + sequence header and PKT[1] OBU[0] header bytes.
        byte[] lvAv1c = hex("810d4c000a0f0000006aefbfe1bcc2fd5091009040");
        byte[] lvKey = hex("0a0f0000006aefbfe1bcc2fd509100904032021000");
        byte[] lvInvSlot1 = hex("320728083020000014"); // oh=16, show=0, refresh=0x02 (slot 1)
        byte[] lvInvSlot2 = hex("320728083040000014"); // refresh=0x04 (slot 2)
        byte[] lvInvSlot3 = hex("320728083080000014"); // refresh=0x08 (slot 3)
        byte[] lvMulti = hex("32072808302000001432021000"); // [show=0, show=1] YouTube style
        byte[] lvShowExist = hex("1a01b8");
        ByteBuffer av1Buf = ByteBuffer.allocate(512);
        av1Buf.putInt(0x49414f31).putInt(3840).putInt(2160);
        av1Buf.putInt(lvAv1c.length).put(lvAv1c);
        sample(av1Buf, 1, lvKey);
        sample(av1Buf, 2, lvInvSlot1);
        sample(av1Buf, 3, lvInvSlot2);
        sample(av1Buf, 4, lvInvSlot3);
        sample(av1Buf, 5, lvMulti);
        sample(av1Buf, 6, lvShowExist);
        av1Buf.flip();
        int av1Magic = av1Buf.getInt();
        AvcProtocol av1Stream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(av1Buf.array(), 4, av1Buf.limit() - 4)),
                av1Magic, false);
        submit(av1Stream, 1, lvKey);
        if (av1Stream.packetRevealed() != 0) throw new AssertionError("visible keyframe modified");
        submit(av1Stream, 2, concat(lvInvSlot1, hex("1a0198")));
        if (av1Stream.packetRevealed() != 1 || av1Stream.lastRevealSlot() != 1)
            throw new AssertionError("slot 1 reveal mismatch");
        submit(av1Stream, 3, concat(lvInvSlot2, hex("1a01a8")));
        if (av1Stream.packetRevealed() != 2 || av1Stream.lastRevealSlot() != 2)
            throw new AssertionError("slot 2 reveal mismatch");
        submit(av1Stream, 4, concat(lvInvSlot3, hex("1a01b8")));
        if (av1Stream.packetRevealed() != 3 || av1Stream.lastRevealSlot() != 3)
            throw new AssertionError("slot 3 reveal mismatch");
        submit(av1Stream, 5, lvMulti);
        submit(av1Stream, 6, lvShowExist);
        if (av1Stream.packetRevealed() != 3)
            throw new AssertionError("visible/show_existing packets must stay untouched");

        // Edge case: obu_has_size_field == 0 -> upgrade header byte to |= 0x02, insert LEB128 size, append suffix.
        byte[] noSizeInv = hex("3028083020000014"); // hdr=0x30 (type=6, has_size=0), payload=7 bytes
        ByteBuffer noSizeBuf = ByteBuffer.allocate(256);
        noSizeBuf.putInt(0x49414f31).putInt(3840).putInt(2160).putInt(lvAv1c.length).put(lvAv1c);
        sample(noSizeBuf, 1, noSizeInv);
        noSizeBuf.flip();
        int m2 = noSizeBuf.getInt();
        AvcProtocol noSizeStream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(noSizeBuf.array(), 4, noSizeBuf.limit() - 4)),
                m2, false);
        submit(noSizeStream, 1, concat(lvInvSlot1, hex("1a0198")));

        // Edge case: obu_extension_flag == 1 -> preserve ext byte in 4-byte suffix 1e <ext> 01 98.
        byte[] extInv = hex("362a0728083020000014"); // hdr=0x36 (type=6, ext=1, has_size=1), ext=0x2a
        ByteBuffer extBuf = ByteBuffer.allocate(256);
        extBuf.putInt(0x49414f31).putInt(3840).putInt(2160).putInt(lvAv1c.length).put(lvAv1c);
        sample(extBuf, 1, extInv);
        extBuf.flip();
        int m3 = extBuf.getInt();
        AvcProtocol extStream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(extBuf.array(), 4, extBuf.limit() - 4)),
                m3, false);
        submit(extStream, 1, concat(extInv, hex("1e2a0198")));

        // Edge case: frame_id_numbers_present_flag == 1 -> encode display_frame_id == current_frame_id.
        // Build minimal seq header: profile=0, still=0, red=0, timing=0, idd=0, op_cnt=0, idc=0, lvl=0,
        // fw_bits=0, fh_bits=0, w=0, h=0, fid_present=1, delta_m2=0 (len=2), add_m1=0 (len=1 -> fidLen=3),
        // skip 7 (0), enable_oh=0, choose_sct=0, force_sct=0.
        // Bits: 000(3) 0(1) 0(1) 0(1) 0(1) 00000(5) 000000000000(12) 00000(5) 0000(4) 0000(4) 0(1) 0(1)
        //       1(1@bit39) 0000(4) 000(3) 0000000(7) 0(1) 0(1) 0(1) = 57 bits
        byte[] fidSeqPayload = new byte[]{0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00};
        AvcProtocol.Av1Seq fidSeq = new AvcProtocol.Av1Seq();
        fidSeq.parse(fidSeqPayload, 0, fidSeqPayload.length);
        // Frame: ft=1, sf=0, showable=1, er=0, dis_cdf=0, fid=0b101(5), fso=0, prim_ref=000, refresh=0x04(slot 2)
        // Bits: 0 01 0 1 0 0 101 0 000 0000 0100 -> 0010_1001 0100_0000 0001_0000 -> 29 40 10
        byte[] fidFrame = hex("3203294010");
        byte[] fidSuffix = AvcProtocol.av1RevealSuffix(fidFrame, fidFrame.length, fidSeq, new int[4]);
        // Expected payload: 1 010 101 1 -> 0xab => 1a 01 ab
        if (!Arrays.equals(fidSuffix, hex("1a01ab"))) {
            throw new AssertionError("AV1 frame_id reveal mismatch: " + Arrays.toString(fidSuffix));
        }

        // Edge case: invisible KEY_FRAME (ft=0, show=0) must stay untouched even with full refresh
        // (0xff), because AV1 permits showing a keyframe via show_existing_frame only once.
        byte[] invKeyPartial = hex("3203080001");
        AvcProtocol.Av1Seq lvSeq = new AvcProtocol.Av1Seq();
        lvSeq.parseObus(lvAv1c, 4, lvAv1c.length - 4);
        if (AvcProtocol.av1RevealSuffix(invKeyPartial, invKeyPartial.length, lvSeq, new int[4]) != null) {
            throw new AssertionError("partial-refresh invisible KEY_FRAME must not be revealed");
        }
        // Full-refresh hidden KEY_FRAME (ft=0, sf=0, showable=1, oh=16, refresh=0xff):
        // Bits: 0(sef) 00(ft) 0(sf) 1(showable) 0(er) 0(dis_cdf) 0(fso) 000010000(oh) 11111111(refresh)
        // Wait: on lvSeq enableOrderHint=1, ohBits=8 (from lvAv1c): 0000_1000 0_1111111 1_0000000 -> 08 08 7f 80
        // Build via explicit frame header: b0=0x08 (00001000), oh=0x10 (8 bits), refresh=0xff -> 08 10 ff (wait: 16 bits+8=24)
        byte[] invKeyFull = hex("32030800ff");
        byte[] invKeyFullSef = hex("1a0188");
        if (AvcProtocol.av1RevealSuffix(invKeyFull, invKeyFull.length, lvSeq, new int[4]) != null) {
            throw new AssertionError("full-refresh invisible KEY_FRAME must not be revealed");
        }
        ByteBuffer kfBuf = ByteBuffer.allocate(256);
        kfBuf.putInt(0x49414f31).putInt(3840).putInt(2160).putInt(lvAv1c.length).put(lvAv1c);
        sample(kfBuf, 1, invKeyFull);
        sample(kfBuf, 2, invKeyFullSef);
        kfBuf.flip();
        int kfMagic = kfBuf.getInt();
        AvcProtocol kfStream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(kfBuf.array(), 4, kfBuf.limit() - 4)),
                kfMagic, false);
        submit(kfStream, 1, invKeyFull);
        submit(kfStream, 2, invKeyFullSef);
        if (kfStream.packetRevealed() != 0)
            throw new AssertionError("hidden KEY_FRAME + show_existing_frame must pass through untouched");

        // Edge case: showable_frame == 0 on a hidden inter frame must stay untouched.
        byte[] lvInvUnshowable = Arrays.copyOf(lvInvSlot1, lvInvSlot1.length);
        lvInvUnshowable[2] = (byte) (lvInvUnshowable[2] & ~0x08);
        if (AvcProtocol.av1RevealSuffix(lvInvUnshowable, lvInvUnshowable.length, lvSeq, new int[4]) != null) {
            throw new AssertionError("showable_frame=0 inter frame must not be revealed");
        }
        ByteBuffer usBuf = ByteBuffer.allocate(256);
        usBuf.putInt(0x49414f31).putInt(3840).putInt(2160).putInt(lvAv1c.length).put(lvAv1c);
        sample(usBuf, 1, lvInvUnshowable);
        usBuf.flip();
        int usMagic = usBuf.getInt();
        AvcProtocol usStream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(usBuf.array(), 4, usBuf.limit() - 4)),
                usMagic, false);
        submit(usStream, 1, lvInvUnshowable);
        if (usStream.packetRevealed() != 0)
            throw new AssertionError("showable_frame=0 packet must pass through untouched");

        // Edge case: reduced_still_picture_header == 1 must stay untouched.
        byte[] redSeqPayload = new byte[]{0x08}; // 000 0 1 ...
        AvcProtocol.Av1Seq redSeq = new AvcProtocol.Av1Seq();
        redSeq.parse(redSeqPayload, 0, 1);
        if (AvcProtocol.av1RevealSuffix(lvInvSlot1, lvInvSlot1.length, redSeq, new int[4]) != null) {
            throw new AssertionError("reduced_still sequence must not be revealed");
        }

        // VP9 standalone invisible frame superframe synthesis (VP9 Spec §6.2 & Annex B).
        // Real Night.Walk.in.Tokyo profile 2 invisible inter frame: b0=0x94, refresh=0x04 (slot 2).
        // Bits: 10 0 1 0 1 0 0  0 00 00000100 -> 94 02 00 00 (refresh=0x04 shifted by 3 bits: 0_00_00000_100)
        // Wait: 10(2) 0(pl) 1(ph) 0(sef) 1(ft) 0(sf) 0(er) | 0(intraOnly) 00(resetCtx) 00000100(refresh)
        // Byte 0: 0x94, Byte 1: 000_00000 = 0x00, Byte 2: 100_00000 = 0x80 -> 94 00 80
        byte[] vp9Prof2Inv = hex("940080");
        byte[] vp9Prof0Inv = hex("840020"); // profile 0, refresh=0x01 (slot 0)
        byte[] vp9Prof3Inv = hex("b20000"); // profile 3: 10110 010 | 0(er) 0(intraOnly) 00(reset) 00000001(refresh=1)...
        // Exact profile 3: 10(2) 1(pl) 1(ph) 0(res) 0(sef) 1(ft) 0(sf) | 0(er) 0(intraOnly) 00(reset) 0000_1000(refresh=0x08 -> slot 3)
        // Byte 0: 0xb2, Byte 1: 0000_0000 = 0x00, Byte 2: 1000_0000 = 0x80 -> b2 00 80
        byte[] vp9Prof3InvFixed = hex("b20080");
        byte[] vp9Visible = hex("960080");
        byte[] vp9ShowExist = hex("9a");
        byte[] vp9Superframe = hex("940080960080d90300000003000000d9");
        ByteBuffer vp9Buf = ByteBuffer.allocate(512);
        vp9Buf.putInt(0x49565039).putInt(3840).putInt(2160).putInt(0);
        sample(vp9Buf, 1, vp9Prof2Inv);
        sample(vp9Buf, 2, vp9Prof0Inv);
        sample(vp9Buf, 3, vp9Prof3InvFixed);
        sample(vp9Buf, 4, vp9Visible);
        sample(vp9Buf, 5, vp9ShowExist);
        sample(vp9Buf, 6, vp9Superframe);
        vp9Buf.flip();
        int vp9Magic = vp9Buf.getInt();
        AvcProtocol vp9Stream = new AvcProtocol(
                new DataInputStream(new ByteArrayInputStream(vp9Buf.array(), 4, vp9Buf.limit() - 4)),
                vp9Magic, false);
        submit(vp9Stream, 1, concat(vp9Prof2Inv, hex("9ad90300000001000000d9")));
        if (vp9Stream.packetRevealed() != 1 || vp9Stream.lastRevealSlot() != 2)
            throw new AssertionError("VP9 profile 2 slot 2 reveal mismatch");
        submit(vp9Stream, 2, concat(vp9Prof0Inv, hex("88d90300000001000000d9")));
        if (vp9Stream.packetRevealed() != 2 || vp9Stream.lastRevealSlot() != 0)
            throw new AssertionError("VP9 profile 0 slot 0 reveal mismatch");
        submit(vp9Stream, 3, concat(vp9Prof3InvFixed, hex("b4c0d90300000002000000d9")));
        if (vp9Stream.packetRevealed() != 3 || vp9Stream.lastRevealSlot() != 3)
            throw new AssertionError("VP9 profile 3 slot 3 reveal mismatch");
        submit(vp9Stream, 4, vp9Visible);
        submit(vp9Stream, 5, vp9ShowExist);
        submit(vp9Stream, 6, vp9Superframe);
        if (vp9Stream.packetRevealed() != 3)
            throw new AssertionError("VP9 visible/show_existing/superframe must stay untouched");
        // VP9 hidden keyframe requires the 24-bit 0x498342 sync code (Spec §6.2).
        byte[] vp9KeyValid = hex("80498342");
        byte[] vp9KeyTrunc = hex("8000");
        byte[] vp9KeyBadSync = hex("80498343");
        int[] vp9Slot = new int[1];
        if (AvcProtocol.vp9RevealSuffix(vp9KeyValid, vp9KeyValid.length, vp9Slot) == null || vp9Slot[0] != 0)
            throw new AssertionError("valid hidden VP9 keyframe must reveal slot 0");
        if (AvcProtocol.vp9RevealSuffix(vp9KeyTrunc, vp9KeyTrunc.length, new int[1]) != null)
            throw new AssertionError("truncated hidden VP9 keyframe must stay untouched");
        if (AvcProtocol.vp9RevealSuffix(vp9KeyBadSync, vp9KeyBadSync.length, new int[1]) != null)
            throw new AssertionError("VP9 keyframe with bad sync code must stay untouched");
        System.out.println("AvcProtocol OK");
    }
}
