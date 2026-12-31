// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;

/** VideoToolbox link framing. All lengths and tags are big-endian u32s. */
final class AvcProtocol {
    // Bit 5 was the unfenced surface protocol. Never advertise it to an older guest.
    static final int AVC = 1, HEVC = 2, AERIAL = 4, VP9 = 8, AV1 = 16, SURFACES = 64;
    static final int AERIAL_REQUEST = 0x49484130; // IHA0
    static final int FULL_RANGE_PROBE = 0x49484630; // IHF0
    static final int FULL_RANGE_FLAG = 0x00800000;
    static final int RANGE_COPY = 0, RANGE_FULL_TO_VIDEO = 1, RANGE_VIDEO_TO_FULL = 2;
    static final int COLOR_RANGE_UNKNOWN = 0, COLOR_RANGE_FULL = 1, COLOR_RANGE_LIMITED = 2;

    static int rangeConversion(boolean destFullRange, int decoderColorRange) {
        if (destFullRange) return decoderColorRange == COLOR_RANGE_LIMITED ? RANGE_VIDEO_TO_FULL : RANGE_COPY;
        return decoderColorRange == COLOR_RANGE_FULL ? RANGE_FULL_TO_VIDEO : RANGE_COPY;
    }
    // 首字节与旧版的固定回复 1 区分。工厂此时没有 SPS，不能先接管再判断位深。
    static int admission(boolean avc, boolean hevcMain, boolean hevcMain10P010) {
        return 0x80 | (avc ? AVC : 0) | (hevcMain && hevcMain10P010 ? HEVC : 0);
    }

    static int flexibleInputSize(ByteBuffer input, int packedSize) throws IOException {
        if (input == null || input.remaining() < packedSize)
            throw new IOException("Missing or short flexible YUV input buffer");
        return input.remaining();
    }

    // NV12 has one full-resolution Y plane followed by interleaved U,V pairs.
    static void copyPlane(byte[] nv12, int width, int height, int plane, ByteBuffer dst,
                          int rowStride, int pixelStride) throws IOException {
        int cols = plane == 0 ? width : width / 2;
        int rows = plane == 0 ? height : height / 2;
        int src = plane == 0 ? 0 : width * height + plane - 1;
        int start = dst.position();
        long span = (long) (cols - 1) * pixelStride + 1;
        if (pixelStride < 1 || rowStride < span || (long) (rows - 1) * rowStride + span > dst.remaining())
            throw new IOException("Invalid flexible YUV plane layout");
        for (int y = 0; y < rows; y++, src += width) {
            int row = start + y * rowStride;
            if (plane == 0 && pixelStride == 1) {
                dst.position(row);
                dst.put(nv12, src, width);
            } else {
                for (int x = 0; x < cols; x++)
                    dst.put(row + x * pixelStride, nv12[src + x * (plane == 0 ? 1 : 2)]);
            }
        }
    }

    /** Clamps a requested encoder bitrate into a codec's advertised [min, max] range. */
    static int clampBitrate(int requested, int min, int max) {
        if (max <= 0 || min > max) return requested;
        if (requested < min) return min;
        if (requested > max) return max;
        return requested;
    }

    static final int MAX_SAMPLE = 4 * 1024 * 1024;
    private static final int MAX_PENDING = 64;
    private static final byte[] VIDEO_Y = videoLevels(235);
    private static final byte[] VIDEO_UV = videoLevels(240);
    private static final byte[] FULL_Y = fullLevels(219);
    private static final byte[] FULL_UV = fullLevels(224);
    final int width, height, panelWidth, panelHeight;
    final boolean hevc, tenBit, aerial, surfaces, keepFullRange, vp9, av1;
    final ByteBuffer sps, pps, csd0;
    private final DataInputStream in;
    private final HashSet<Long> pending = new HashSet<>();
    private final Av1Seq av1Seq = new Av1Seq();
    private long packetRevealed;
    private int lastRevealSlot = -1;
    private byte[] data = new byte[0];
    private int size = -1; // -1 between samples, 0 after the drain request
    private long submitted;

    private static byte[] videoLevels(int peak) {
        byte[] table = new byte[256];
        for (int i = 0; i < table.length; i++) table[i] = (byte) (16 + (i * (peak - 16) + 127) / 255);
        return table;
    }

    private static byte[] fullLevels(int span) {
        byte[] table = new byte[256];
        int half = span / 2;
        for (int i = 0; i < table.length; i++) {
            if (i <= 16) table[i] = 0;
            else if (i >= 16 + span) table[i] = (byte) 255;
            else table[i] = (byte) (((i - 16) * 255 + half) / span);
        }
        return table;
    }

    // Direct slices start at the crop and the destination is writable, with
    // the given byte offset from the first luma sample to the Cb/Cr plane.
    static native boolean packNativeRange(ByteBuffer dst, int offset, ByteBuffer y, int yRow,
                                          ByteBuffer u, int uRow, ByteBuffer v, int vRow,
                                          int width, int height, boolean tenBit, int rangeMode);

    static boolean packNative(ByteBuffer dst, int offset, ByteBuffer y, int yRow,
                              ByteBuffer u, int uRow, ByteBuffer v, int vRow,
                              int width, int height, boolean tenBit, boolean fullRange) {
        return packNativeRange(dst, offset, y, yRow, u, uRow, v, vRow, width, height, tenBit,
                fullRange ? RANGE_FULL_TO_VIDEO : RANGE_COPY);
    }

    // P010's Cb plane is interleaved Cb/Cr, but its view can end at the last Cb.
    // Read the last pair's Cr from its own view. No row padding crosses the wire.
    void packP010(byte[] dst, ByteBuffer y, int yRow, ByteBuffer u, int uRow,
                  ByteBuffer v, int vRow) throws IOException {
        int row = 2 * width;
        if (yRow < row || uRow < row || vRow < row ||
                y.remaining() < (long) (height - 1) * yRow + row ||
                u.remaining() < (long) (height / 2 - 1) * uRow + row - 2 ||
                v.remaining() < (long) (height / 2 - 1) * vRow + row - 2)
            throw new IOException("Short P010 plane");
        int y0 = y.position(), u0 = u.position(), v0 = v.position();
        for (int i = 0; i < height; i++) {
            y.position(y0 + i * yRow);
            y.get(dst, i * row, row);
        }
        for (int i = 0; i < height / 2; i++) {
            int dstRow = (height + i) * row;
            u.position(u0 + i * uRow);
            u.get(dst, dstRow, row - 2);
            v.position(v0 + i * vRow + row - 4);
            v.get(dst, dstRow + row - 2, 2);
        }
    }

    // Only a range-converting Main 10 stream needs the 1024-entry tables.
    private static final class P010 {
        static final short[] Y = levels(876), UV = levels(896);
        static final short[] FULL_Y = fullLevels(876), FULL_UV = fullLevels(896);

        private static short[] levels(int span) {
            short[] table = new short[1024];
            for (int i = 0; i < table.length; i++)
                table[i] = (short) ((64 + (i * span + 511) / 1023) << 6);
            return table;
        }

        private static short[] fullLevels(int span) {
            short[] table = new short[1024];
            int half = span / 2;
            for (int i = 0; i < table.length; i++) {
                if (i <= 64) table[i] = 0;
                else if (i >= 64 + span) table[i] = (short) (1023 << 6);
                else table[i] = (short) ((((i - 64) * 1023 + half) / span) << 6);
            }
            return table;
        }

        // P010 and x420/xf20 use the high ten bits of each little-endian word.
        static void convert(byte[] data, int start, int end, short[] table) {
            for (int i = start; i < end; i += 2) {
                int sample = ((data[i] & 255) >> 6) | ((data[i + 1] & 255) << 2);
                short word = table[sample];
                data[i] = (byte) word;
                data[i + 1] = (byte) (word >> 8);
            }
        }
    }

    // Rescale between full and video range when decoder output disagrees with negotiated format.
    void convertRange(byte[] nv12, int rangeMode) {
        if (rangeMode == RANGE_COPY) return;
        int chroma = width * height;
        if (tenBit && !aerial) {
            P010.convert(nv12, 0, 2 * chroma, rangeMode == RANGE_FULL_TO_VIDEO ? P010.Y : P010.FULL_Y);
            P010.convert(nv12, 2 * chroma, nv12.length, rangeMode == RANGE_FULL_TO_VIDEO ? P010.UV : P010.FULL_UV);
            return;
        }
        byte[] yTbl = rangeMode == RANGE_FULL_TO_VIDEO ? VIDEO_Y : FULL_Y;
        byte[] uvTbl = rangeMode == RANGE_FULL_TO_VIDEO ? VIDEO_UV : FULL_UV;
        for (int i = 0; i < chroma; i++) nv12[i] = yTbl[nv12[i] & 255];
        for (int i = chroma; i < nv12.length; i++) nv12[i] = uvTbl[nv12[i] & 255];
    }

    void toVideoRange(byte[] nv12, boolean fullRange) {
        convertRange(nv12, fullRange ? RANGE_FULL_TO_VIDEO : RANGE_COPY);
    }

    AvcProtocol(DataInputStream in, int magic, boolean aerialReady) throws IOException {
        this.in = in;
        surfaces = (magic & 0x80000000) != 0;
        boolean supportsFull = (magic & FULL_RANGE_FLAG) != 0;
        magic &= 0x7f7fffff;
        aerial = magic == 0x49485632;
        if (aerial != aerialReady) throw new IOException("Unexpected Aerial header");
        hevc = aerial || magic == 0x49485631;
        vp9 = magic == 0x49565039; // IVP9
        av1 = magic == 0x49414f31; // IAO1 (IAV1 already denotes AVC)
        if (!hevc && !vp9 && !av1 && magic != 0x49415631) throw new IOException("Bad video header");
        if (supportsFull && (!hevc || aerial)) throw new IOException("Unexpected full-range header");
        width = in.readInt();
        height = in.readInt();
        if (width <= 0 || height <= 0 || ((width | height) & 1) != 0 ||
                width > 4096 || height > 4096 || width * height > 4096 * 2304)
            throw new IOException("Bad dimensions");
        panelWidth = aerial ? in.readInt() : 0;
        panelHeight = aerial ? in.readInt() : 0;
        if (vp9 || av1) {
            int n = in.readInt();
            if (n < 0 || n > 65535) throw new IOException("Bad configuration length");
            byte[] record = new byte[n];
            in.readFully(record);
            tenBit = n != 0 && configurationDepth(record);
            keepFullRange = false;
            sps = pps = null;
            // MediaCodec accepts av1C. Its optional VP9 CodecPrivate is
            // a different format from vpcC, so use the in-band headers.
            csd0 = av1 && n != 0 ? ByteBuffer.wrap(record) : null;
            if (av1 && n > 4) av1Seq.parseObus(record, 4, n - 4);
        } else if (hevc) {
            ByteBuffer vps = parameter(32);
            sps = parameter(33);
            pps = parameter(34);
            HevcSps parsed = new HevcSps(sps.array());
            tenBit = parsed.tenBit(width, height);
            keepFullRange = supportsFull && !aerial && parsed.vuiFullRange();
            csd0 = ByteBuffer.allocate(vps.remaining() + sps.remaining() + pps.remaining());
            csd0.put(vps).put(sps.duplicate()).put(pps.duplicate());
            csd0.flip();
        } else {
            sps = parameter(7);
            pps = parameter(8);
            csd0 = sps;
            tenBit = false;
            keepFullRange = false;
        }
    }

    // WebM VP Codec ISO Media File Format Binding §2 and AV1 ISOBMFF §2.3.
    // Limit the bridge to the 4:2:0 profiles supported by the pixel pool.
    private boolean configurationDepth(byte[] b) throws IOException {
        if (vp9) {
            if (b.length < 12 || b[0] != 1 || b[1] != 0 || b[2] != 0 || b[3] != 0 ||
                    ((b[10] & 255) << 8 | b[11] & 255) != b.length - 12)
                throw new IOException("Invalid vpcC");
            int depth = (b[6] & 255) >> 4;
            if ((b[6] & 14) > 2 || !(b[4] == 0 && depth == 8 || b[4] == 2 && depth == 10))
                throw new IOException("Unsupported VP9 profile");
            return depth == 10;
        }
        if (b.length < 4 || (b[0] & 255) != 0x81 || (b[1] & 0xe0) != 0 || (b[2] & 0x3c) != 0x0c)
            throw new IOException("Unsupported av1C");
        return (b[2] & 0x40) != 0;
    }

    // Camera mode 8 accepts exactly one SPS/PPS pair. Only a missing or
    // empty csd-1 lets the PPS follow the SPS in csd-0. Consume duplicates
    // of the codec buffers so their positions, limits and byte order stay intact.
    static byte[][] encoderParameterSets(ByteBuffer csd0, ByteBuffer csd1) throws IOException {
        if (csd0 == null) throw new IOException("Missing AVC configuration");
        ByteBuffer first = csd0.duplicate();
        ByteBuffer second = csd1 == null || !csd1.hasRemaining() ? first : csd1.duplicate();
        byte[] sps = readEncoderParameter(first, 7);
        byte[] pps = readEncoderParameter(second, 8);
        if (first.hasRemaining() || second.hasRemaining()) throw new IOException("Extra AVC parameter set");
        return new byte[][]{sps, pps};
    }

    // H.264 Annex B: start codes and trailing zero bytes are outside each NAL.
    private static byte[] readEncoderParameter(ByteBuffer data, int type) throws IOException {
        int pos = data.position(), end = data.limit();
        while (pos < end && data.get(pos) == 0) ++pos;
        if (pos - data.position() < 2 || pos == end || data.get(pos) != 1)
            throw new IOException("Expected Annex B parameter set");
        int start = ++pos, zeros = 0;
        while (pos < end) {
            byte b = data.get(pos);
            if (b == 1 && zeros >= 2) break;
            zeros = b == 0 ? zeros + 1 : 0;
            ++pos;
        }
        int size = pos - zeros - start;
        if (size < 2 || size > 65535) throw new IOException("Bad AVC parameter size");
        int header = data.get(start) & 255;
        if ((header & 0x9f) != type || (header & 0x60) == 0) throw new IOException("Unexpected AVC parameter set");
        byte[] result = new byte[size];
        data.position(start);
        data.get(result);
        if (pos == end) data.position(end);  // discard trailing padding at the end of the buffer
        return result;
    }

    // Only the parameter sets arrive without Annex B start codes.
    private ByteBuffer parameter(int type) throws IOException {
        int length = in.readInt();
        if (length < 2 || length > 65535) throw new IOException("Bad parameter size");
        byte[] bytes = new byte[4 + length];
        bytes[3] = 1;
        in.readFully(bytes, 4, length);
        if (hevc) {
            if (length < 3 || (bytes[4] & 255) != type * 2 || bytes[5] != 1)
                throw new IOException("Bad HEVC parameter header");
        } else if ((bytes[4] & 0x9f) != type) throw new IOException("Bad parameter type");
        return ByteBuffer.wrap(bytes);
    }

    // H.265 sections 7.3.2.2 and 7.3.3. A Main 10 profile may still carry 8-bit pictures;
    // read the actual sample depths before committing to a frame size in the handshake.
    private static final class HevcSps {
        private final byte[] rbsp;
        private int pos, bits;

        HevcSps(byte[] nal) throws IOException {
            rbsp = new byte[nal.length];
            // Skip the Annex B prefix, two-byte NAL header and emulation prevention bytes.
            int count = 0, zeros = 0;
            for (int i = 6; i < nal.length; i++) {
                if (zeros == 2 && nal[i] == 3) {
                    if (i + 1 == nal.length || (nal[i + 1] & 255) > 3) throw new IOException("Bad SPS escape");
                    zeros = 0;
                    continue;
                }
                rbsp[count++] = nal[i];
                zeros = nal[i] == 0 ? zeros + 1 : 0;
            }
            bits = count * 8;
        }

        private int read(int n) throws IOException {
            if (pos + n > bits) throw new IOException("Short HEVC SPS");
            int value = 0;
            for (int i = 0; i < n; i++, pos++)
                value = (value << 1) | ((rbsp[pos >> 3] >> (7 - (pos & 7))) & 1);
            return value;
        }

        private int ue() throws IOException {
            int n = 0;
            while (read(1) == 0) if (++n > 16) throw new IOException("Oversized SPS field");
            return (1 << n) - 1 + read(n);
        }

        private int layers;

        boolean tenBit(int width, int height) throws IOException {
            layers = (read(8) >> 1) & 7;
            if (layers > 6) throw new IOException("Bad HEVC sub-layer count");
            pos += 96; // general profile, compatibility, constraints and level
            int subBits = 0;
            for (int i = 0; i < layers; i++) subBits += read(1) * 88 + read(1) * 8;
            if (layers != 0) pos += 2 * (8 - layers) + subBits;
            if (ue() > 15 || ue() != 1) throw new IOException("Expected HEVC 4:2:0");
            int w = ue(), h = ue();
            if (read(1) != 0) {
                w -= 2 * (ue() + ue());
                h -= 2 * (ue() + ue());
            }
            int depth = ue();
            if (w != width || h != height || depth != ue() || (depth != 0 && depth != 2))
                throw new IOException("Unsupported HEVC geometry or bit depth");
            return depth == 2;
        }

        // Best-effort H.265 §7.3.2.2.1 / §E.2.1 VUI video_full_range_flag parse.
        // Preserving full range end-to-end avoids double range conversion on DV Profile 5.
        boolean vuiFullRange() {
            try {
                int log2MaxPoc = ue() + 4;
                if (log2MaxPoc > 16) return false;
                boolean subOrdering = read(1) != 0;
                for (int i = subOrdering ? 0 : layers; i <= layers; i++) {
                    ue(); ue(); ue();
                }
                for (int i = 0; i < 6; i++) ue();
                if (read(1) != 0 && read(1) != 0) return false; // custom scaling list
                read(2); // amp_enabled_flag, sample_adaptive_offset_enabled_flag
                if (read(1) != 0) { // pcm_enabled_flag
                    read(8); ue(); ue(); read(1);
                }
                int numStRps = ue();
                if (numStRps > 64) return false;
                int[] rpsSizes = new int[numStRps];
                for (int i = 0; i < numStRps; i++) {
                    if (i != 0 && read(1) != 0) {
                        read(1); ue();
                        int refCount = rpsSizes[i - 1] + 1, count = 0;
                        // Short-circuit || matches H.265 §7.3.7: use_delta_flag is read only
                        // when used_by_curr_pic_flag is 0.
                        for (int j = 0; j < refCount; j++) {
                            if (read(1) != 0 || read(1) != 0) count++;
                        }
                        rpsSizes[i] = count;
                    } else {
                        int neg = ue(), posPics = ue();
                        for (int j = 0; j < neg; j++) { ue(); read(1); }
                        for (int j = 0; j < posPics; j++) { ue(); read(1); }
                        rpsSizes[i] = neg + posPics;
                    }
                }
                if (read(1) != 0) { // long_term_ref_pics_present_flag
                    int numLt = ue();
                    if (numLt > 32) return false;
                    for (int i = 0; i < numLt; i++) { read(log2MaxPoc); read(1); }
                }
                read(2); // sps_temporal_mvp_enabled_flag, strong_intra_smoothing_enabled_flag
                if (read(1) == 0) return false; // vui_parameters_present_flag
                if (read(1) != 0 && read(8) == 255) { read(16); read(16); } // aspect_ratio_info
                if (read(1) != 0) read(1); // overscan_info
                if (read(1) != 0) { // video_signal_type_present_flag
                    read(3); // video_format
                    return read(1) != 0; // video_full_range_flag
                }
            } catch (IOException ignored) {
                return false;
            }
            return false;
        }
    }

    int readSample() throws IOException {
        if (size != -1) throw new IOException("Unexpected video request");
        size = in.readInt();
        if (size == 0) return 0; // no tag or payload
        if (size < (vp9 || av1 ? 1 : 4) || size > MAX_SAMPLE) throw new IOException("Bad access unit size");
        if (Integer.toUnsignedLong(in.readInt()) != submitted + 1) throw new IOException("Bad input tag");
        if (size > data.length) data = new byte[Math.min(MAX_SAMPLE, size * 2)];
        in.readFully(data, 0, size);
        if (vp9 || av1) {
            if (vp9 ? (data[0] & 0xc0) != 0x80 : (data[0] & 0x81) != 0)
                throw new IOException("Invalid video packet");
            if (av1) {
                int[] meta = new int[4];
                byte[] suffix = av1RevealSuffix(data, size, av1Seq, meta);
                if (suffix != null) {
                    byte[] leb = meta[1] >= 0 ? encodeLeb128(meta[3]) : null;
                    int extra = suffix.length + (leb != null ? leb.length : 0);
                    if (size + extra <= MAX_SAMPLE) {
                        if (size + extra > data.length) {
                            data = java.util.Arrays.copyOf(data,
                                    Math.min(MAX_SAMPLE, Math.max(size + extra, data.length * 2)));
                        }
                        if (leb != null) {
                            int payloadOff = meta[1] + meta[2];
                            System.arraycopy(data, payloadOff, data, payloadOff + leb.length, meta[3]);
                            data[meta[1]] |= 0x02;
                            System.arraycopy(leb, 0, data, payloadOff, leb.length);
                            size += leb.length;
                        }
                        System.arraycopy(suffix, 0, data, size, suffix.length);
                        size += suffix.length;
                        packetRevealed++;
                        lastRevealSlot = meta[0];
                    }
                }
            } else if (vp9) {
                int[] slotOut = new int[1];
                byte[] suffix = vp9RevealSuffix(data, size, slotOut);
                if (suffix != null && size + suffix.length <= MAX_SAMPLE) {
                    if (size + suffix.length > data.length) {
                        data = java.util.Arrays.copyOf(data,
                                Math.min(MAX_SAMPLE, Math.max(size + suffix.length, data.length * 2)));
                    }
                    System.arraycopy(suffix, 0, data, size, suffix.length);
                    size += suffix.length;
                    packetRevealed++;
                    lastRevealSlot = slotOut[0];
                }
            }
            return size;
        }
        if (data[0] != 0 || data[1] != 0 ||
                !(data[2] == 1 || (size >= 5 && data[2] == 0 && data[3] == 1)))
            throw new IOException("Expected Annex B access unit");
        if (hevc) {
            int start = data[2] == 1 ? 3 : 4;
            if (size < start + 3 || (data[start] & 0x81) != 0 ||
                    (data[start + 1] & 0xf8) != 0 || (data[start + 1] & 7) == 0)
                throw new IOException("Bad HEVC NAL header");
        } else {
            size = stripTrailingNonVcl(data, size);
        }
        return size;
    }

    // Per ITU-T H.264 7.4.1.2.3, SEI (6), AUD (9), and filler (12) NALs after VCL slices
    // start a new Annex B access unit. Some AVCC/MP4 streams append a trailing SEI after
    // an IDR slice, which stalls Samsung Exynos s5p-mfc-dec on the first picture.
    // Strip only trailing SEI/AUD/filler suffixes that follow the last VCL slice.
    static int stripTrailingNonVcl(byte[] buf, int len) {
        boolean seenVcl = false;
        int trailingStart = -1;
        int i = 0;
        while (i + 3 < len) {
            int sc = 0;
            if (i + 4 < len && buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 0 && buf[i + 3] == 1)
                sc = 4;
            else if (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1)
                sc = 3;
            if (sc == 0) {
                i++;
                continue;
            }
            int type = buf[i + sc] & 31;
            if (type >= 1 && type <= 5) {
                seenVcl = true;
                trailingStart = -1;
            } else if (seenVcl && (type == 6 || type == 9 || type == 12)) {
                if (trailingStart < 0) trailingStart = i;
            } else {
                trailingStart = -1;
            }
            i += sc + 1;
        }
        return trailingStart > 0 ? trailingStart : len;
    }

    private static final class BitReader {
        private final byte[] buf;
        private final int base, end;
        private int pos;
        boolean ok = true;

        BitReader(byte[] buf, int off, int len) {
            this.buf = buf;
            this.base = off * 8;
            this.end = len * 8;
        }

        int read(int n) {
            if (n == 0) return 0;
            if (n < 0 || n > 32 || pos + n > end) {
                ok = false;
                return 0;
            }
            int v = 0;
            for (int i = 0; i < n; i++, pos++) {
                int bi = base + pos;
                v = (v << 1) | ((buf[bi >> 3] >> (7 - (bi & 7))) & 1);
            }
            return v;
        }

        void skip(int n) {
            if (n < 0 || pos + n > end) {
                ok = false;
                return;
            }
            pos += n;
        }

        void skipUvlc() {
            int lz = 0;
            while (read(1) == 0 && ok) {
                if (++lz >= 32) return;
            }
            if (lz > 0) skip(lz);
        }
    }

    // Clean-room AOM AV1 §5.5.1 / §5.9.2 sequence header state needed to parse
    // uncompressed_header() up to refresh_frame_flags and emit a minimal
    // show_existing_frame OBU for standalone invisible packets.
    static final class Av1Seq {
        boolean valid, reducedStill, decoderModelInfoPresent, equalPictureInterval;
        boolean frameIdPresent, enableOrderHint;
        int bufferRemovalTimeLength, framePresentationTimeLength, opCnt;
        int frameIdLen, orderHintBits, forceScreenContentTools, forceIntegerMv;
        int[] opIdc = new int[0];
        boolean[] opDecoderModel = new boolean[0];

        void parse(byte[] buf, int off, int len) {
            BitReader r = new BitReader(buf, off, len);
            r.skip(3); // seq_profile
            r.skip(1); // still_picture
            boolean reduced = r.read(1) != 0; // reduced_still_picture_header
            if (reduced) {
                if (r.ok) {
                    valid = true;
                    reducedStill = true;
                }
                return;
            }
            boolean timing = r.read(1) != 0;
            boolean eqInterval = false, decModel = false;
            int bufDelayLen = 0, removalLen = 0, presLen = 0;
            if (timing) {
                r.skip(32); // num_units_in_display_tick
                r.skip(32); // time_scale
                eqInterval = r.read(1) != 0;
                if (eqInterval) r.skipUvlc();
                decModel = r.read(1) != 0;
                if (decModel) {
                    bufDelayLen = r.read(5) + 1;
                    r.skip(32); // num_units_in_decoding_tick
                    removalLen = r.read(5) + 1;
                    presLen = r.read(5) + 1;
                }
            }
            boolean idd = r.read(1) != 0;
            int cnt = r.read(5) + 1;
            int[] idc = new int[cnt];
            boolean[] dm = new boolean[cnt];
            for (int i = 0; i < cnt; i++) {
                idc[i] = r.read(12);
                int lvl = r.read(5);
                if (lvl > 7) r.skip(1); // seq_tier
                if (decModel) {
                    dm[i] = r.read(1) != 0;
                    if (dm[i]) {
                        r.skip(bufDelayLen);
                        r.skip(bufDelayLen);
                        r.skip(1);
                    }
                }
                if (idd && r.read(1) != 0) r.skip(4);
            }
            int fwBits = r.read(4) + 1;
            int fhBits = r.read(4) + 1;
            r.skip(fwBits);
            r.skip(fhBits);
            boolean fidPresent = r.read(1) != 0;
            int fidLen = 0;
            if (fidPresent) fidLen = (r.read(4) + 2) + (r.read(3) + 1);
            r.skip(7); // 128sb, filter_intra, intra_edge, interintra, masked, warped, dual_filter
            boolean enableOh = r.read(1) != 0;
            if (enableOh) r.skip(2); // jnt_comp, ref_frame_mvs
            int forceSct = r.read(1) != 0 ? 2 : r.read(1);
            int forceImv = forceSct > 0 ? (r.read(1) != 0 ? 2 : r.read(1)) : 2;
            int ohBits = enableOh ? r.read(3) + 1 : 0;
            if (!r.ok) return;
            valid = true;
            reducedStill = false;
            decoderModelInfoPresent = decModel;
            equalPictureInterval = eqInterval;
            bufferRemovalTimeLength = removalLen;
            framePresentationTimeLength = presLen;
            opCnt = cnt;
            opIdc = idc;
            opDecoderModel = dm;
            frameIdPresent = fidPresent;
            frameIdLen = fidLen;
            enableOrderHint = enableOh;
            orderHintBits = ohBits;
            forceScreenContentTools = forceSct;
            forceIntegerMv = forceImv;
        }

        void parseObus(byte[] buf, int off, int len) {
            int pos = off, end = off + len;
            while (pos < end) {
                int hdr = buf[pos++] & 0xff;
                int obuType = (hdr >> 3) & 0x0f;
                boolean ext = (hdr & 0x04) != 0;
                boolean hasSize = (hdr & 0x02) != 0;
                if (ext) {
                    if (pos >= end) return;
                    pos++;
                }
                int obuSize;
                if (hasSize) {
                    long sz = 0;
                    int shift = 0;
                    boolean done = false;
                    for (int i = 0; i < 8; i++) {
                        if (pos >= end) return;
                        int b = buf[pos++] & 0xff;
                        sz |= ((long) (b & 0x7f)) << shift;
                        if ((b & 0x80) == 0) {
                            done = true;
                            break;
                        }
                        shift += 7;
                    }
                    if (!done || sz < 0 || sz > end - pos) return;
                    obuSize = (int) sz;
                } else {
                    obuSize = end - pos;
                }
                if (obuType == 1) parse(buf, pos, obuSize);
                pos += obuSize;
            }
        }
    }

    private static byte[] encodeLeb128(int value) {
        byte[] tmp = new byte[5];
        int n = 0;
        int v = value;
        do {
            int b = v & 0x7f;
            v >>>= 7;
            if (v != 0) b |= 0x80;
            tmp[n++] = (byte) b;
        } while (v != 0);
        return java.util.Arrays.copyOf(tmp, n);
    }

    private static void putBits(byte[] dst, int[] bitPos, int value, int n) {
        for (int i = n - 1; i >= 0; i--) {
            int b = (value >> i) & 1;
            int p = bitPos[0]++;
            if (b != 0) dst[p >> 3] |= (byte) (1 << (7 - (p & 7)));
        }
    }

    // FFmpeg av1dec + videotoolbox_av1 submits each invisible alt-ref OBU synchronously and
    // expects a CVPixelBuffer back, whereas MediaCodec emits nothing for show_frame==0.
    // Append a minimal OBU_FRAME_HEADER(show_existing_frame=1, slot) per AOM AV1 §5.9.2 / §7.20
    // so MediaCodec outputs the just-decoded slot without altering DPB slots, CDFs, or motion vectors.
    // metaOut receives {slot, lastObuStart (-1 if already has_size), lastObuHdrLen, lastObuPayloadLen}.
    static byte[] av1RevealSuffix(byte[] buf, int len, Av1Seq seq, int[] metaOut) {
        boolean sawFrame = false, sawVisible = false;
        int lastFramePos = -1, lastFrameSize = 0, lastFrameExtByte = -1;
        boolean lastObuHasSize = true;
        int lastObuStart = -1, lastObuHdrLen = 0, lastObuPayloadLen = 0;
        int pos = 0;
        while (pos < len) {
            int start = pos;
            int hdr = buf[pos++] & 0xff;
            int obuType = (hdr >> 3) & 0x0f;
            boolean ext = (hdr & 0x04) != 0;
            boolean hasSize = (hdr & 0x02) != 0;
            int extByte = -1;
            if (ext) {
                if (pos >= len) return null;
                extByte = buf[pos++] & 0xff;
            }
            int hdrLen = pos - start;
            int obuSize;
            if (hasSize) {
                long sz = 0;
                int shift = 0;
                boolean done = false;
                for (int i = 0; i < 8; i++) {
                    if (pos >= len) return null;
                    int b = buf[pos++] & 0xff;
                    sz |= ((long) (b & 0x7f)) << shift;
                    if ((b & 0x80) == 0) {
                        done = true;
                        break;
                    }
                    shift += 7;
                }
                if (!done || sz < 0 || sz > len - pos) return null;
                obuSize = (int) sz;
            } else {
                obuSize = len - pos;
            }
            if (obuType == 1 && obuSize >= 1) { // OBU_SEQUENCE_HEADER
                seq.parse(buf, pos, obuSize);
            } else if (obuType == 3 || obuType == 6) { // OBU_FRAME_HEADER or OBU_FRAME
                sawFrame = true;
                if (seq.reducedStill || obuSize < 1) {
                    sawVisible = true;
                } else {
                    int fb = buf[pos] & 0xff;
                    // show_existing_frame is bit 7; show_frame is bit 4.
                    if ((fb & 0x80) != 0 || (fb & 0x10) != 0) {
                        sawVisible = true;
                    } else {
                        lastFramePos = pos;
                        lastFrameSize = obuSize;
                        lastFrameExtByte = extByte;
                    }
                }
            }
            lastObuHasSize = hasSize;
            lastObuStart = start;
            lastObuHdrLen = hdrLen;
            lastObuPayloadLen = obuSize;
            pos += obuSize;
        }
        if (!sawFrame || sawVisible || !seq.valid || seq.reducedStill || lastFramePos < 0) return null;

        BitReader r = new BitReader(buf, lastFramePos, lastFrameSize);
        int sef = r.read(1);
        int ft = r.read(2);
        int sf = r.read(1);
        if (sef != 0 || sf != 0 || ft == 0) return null;
        if (r.read(1) == 0) return null; // showable_frame
        int errRes = ft == 3 ? 1 : r.read(1);
        r.read(1); // disable_cdf_update
        int allowSct = seq.forceScreenContentTools == 2 ? r.read(1) : seq.forceScreenContentTools;
        if (allowSct != 0 && seq.forceIntegerMv == 2) r.skip(1); // force_integer_mv
        int frameId = seq.frameIdPresent ? r.read(seq.frameIdLen) : 0;
        if (ft != 3) r.skip(1); // frame_size_override_flag
        if (seq.enableOrderHint) r.skip(seq.orderHintBits);
        if (ft != 0 && ft != 2 && errRes == 0) r.skip(3); // primary_ref_frame
        if (seq.decoderModelInfoPresent && r.read(1) != 0) {
            int tid = lastFrameExtByte >= 0 ? (lastFrameExtByte >> 5) & 7 : 0;
            int sid = lastFrameExtByte >= 0 ? (lastFrameExtByte >> 3) & 3 : 0;
            for (int i = 0; i < seq.opCnt; i++) {
                if (seq.opDecoderModel[i]) {
                    int idc = seq.opIdc[i];
                    if (idc == 0 || (((idc >> tid) & 1) != 0 && ((idc >> (sid + 8)) & 1) != 0))
                        r.skip(seq.bufferRemovalTimeLength);
                }
            }
        }
        int refresh = ft == 3 ? 0xff : r.read(8);
        if (!r.ok || refresh <= 0) return null;
        int slot = Integer.numberOfTrailingZeros(refresh);

        int payloadBits = 1 + 3
                + (seq.decoderModelInfoPresent && !seq.equalPictureInterval ? seq.framePresentationTimeLength : 0)
                + (seq.frameIdPresent ? seq.frameIdLen : 0)
                + 1;
        int payloadLen = (payloadBits + 7) >> 3;
        byte[] payload = new byte[payloadLen];
        int[] bp = {0};
        putBits(payload, bp, 1, 1); // show_existing_frame = 1
        putBits(payload, bp, slot, 3);
        if (seq.decoderModelInfoPresent && !seq.equalPictureInterval)
            putBits(payload, bp, 0, seq.framePresentationTimeLength);
        if (seq.frameIdPresent) putBits(payload, bp, frameId, seq.frameIdLen);
        putBits(payload, bp, 1, 1); // trailing bit

        int hdrLen = lastFrameExtByte >= 0 ? 2 : 1;
        byte[] suffix = new byte[hdrLen + 1 + payloadLen];
        suffix[0] = (byte) (lastFrameExtByte >= 0 ? 0x1e : 0x1a); // OBU_FRAME_HEADER (3), has_size=1
        if (lastFrameExtByte >= 0) suffix[1] = (byte) lastFrameExtByte;
        suffix[hdrLen] = (byte) payloadLen;
        System.arraycopy(payload, 0, suffix, hdrLen + 1, payloadLen);

        if (metaOut != null) {
            metaOut[0] = slot;
            metaOut[1] = lastObuHasSize ? -1 : lastObuStart;
            metaOut[2] = lastObuHdrLen;
            metaOut[3] = lastObuPayloadLen;
        }
        return suffix;
    }

    // Clean-room VP9 Bitstream Spec §6.2 & Annex B: wrap a standalone invisible VP9 frame
    // into a 2-frame superframe appending show_existing_frame(1, slot) so MediaCodec emits
    // the decoded reference picture required synchronously by FFmpeg vp9 + videotoolbox_vp9.
    static byte[] vp9RevealSuffix(byte[] buf, int len, int[] slotOut) {
        if (len < 2) return null;
        // Leave existing VP9 superframes untouched.
        int tail = buf[len - 1] & 0xff;
        if ((tail & 0xe0) == 0xc0) {
            int bsz = ((tail >> 3) & 3) + 1;
            int cnt = (tail & 7) + 1;
            int idx = 2 + bsz * cnt;
            if (len >= idx && (buf[len - idx] & 0xff) == tail) {
                long sum = 0;
                int off = len - idx + 1;
                for (int i = 0; i < cnt; i++) {
                    long sz = 0;
                    for (int b = 0; b < bsz; b++) sz |= ((long) (buf[off + i * bsz + b] & 0xff)) << (8 * b);
                    sum += sz;
                }
                if (sum == len - idx) return null;
            }
        }
        BitReader r = new BitReader(buf, 0, len);
        int marker = r.read(2);
        if (marker != 2) return null;
        int pl = r.read(1);
        int ph = r.read(1);
        int profile = (ph << 1) | pl;
        if (profile == 3 && r.read(1) != 0) return null;
        if (r.read(1) != 0) return null; // show_existing_frame
        int ft = r.read(1); // 0=KEY, 1=INTER
        if (r.read(1) != 0) return null; // show_frame
        int er = r.read(1); // error_resilient_mode
        int refresh;
        if (ft == 0) {
            if (r.read(24) != 0x498342) return null; // VP9 keyframe sync code
            refresh = 0xff;
        } else {
            int intraOnly = r.read(1);
            if (er == 0) r.skip(2); // reset_frame_context
            if (intraOnly != 0) {
                if (r.read(24) != 0x498342) return null; // sync code
                if (profile > 0) {
                    if (profile >= 2) r.skip(1); // ten_or_twelve_bit
                    int cs = r.read(3); // color_space
                    if (cs != 7) {
                        r.skip(1); // color_range
                        if (profile == 1 || profile == 3) r.skip(3); // subsampling_x/y, reserved
                    } else if (profile == 1 || profile == 3) {
                        r.skip(1); // reserved_zero
                    }
                }
                refresh = r.read(8);
            } else {
                refresh = r.read(8);
            }
        }
        if (!r.ok || refresh <= 0) return null;
        int slot = Integer.numberOfTrailingZeros(refresh);
        byte[] sefFrame = profile == 0 ? new byte[]{(byte) (0x88 | slot)}
                : profile == 1 ? new byte[]{(byte) (0xa8 | slot)}
                : profile == 2 ? new byte[]{(byte) (0x98 | slot)}
                : new byte[]{(byte) (0xb4 | (slot >> 2)), (byte) ((slot & 3) << 6)};
        byte[] suffix = new byte[sefFrame.length + 10];
        System.arraycopy(sefFrame, 0, suffix, 0, sefFrame.length);
        int p = sefFrame.length;
        suffix[p++] = (byte) 0xd9; // superframe marker: 4-byte LE sizes, 2 frames
        for (int b = 0; b < 4; b++) suffix[p++] = (byte) (len >>> (8 * b));
        for (int b = 0; b < 4; b++) suffix[p++] = (byte) (sefFrame.length >>> (8 * b));
        suffix[p] = (byte) 0xd9;
        if (slotOut != null) slotOut[0] = slot;
        return suffix;
    }

    long packetRevealed() { return packetRevealed; }

    int lastRevealSlot() { return lastRevealSlot; }

    String sampleHeadHex(int maxBytes) {
        int n = Math.min(Math.max(size, 0), maxBytes);
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            int b = data[i] & 0xff;
            if (b < 16) sb.append('0');
            sb.append(Integer.toHexString(b));
        }
        return sb.toString();
    }

    // The decoder can return older frames while we wait for an input buffer. Register
    // the new tag only once the buffer is available.
    long putSample(ByteBuffer buffer) throws IOException {
        if (size <= 0 || buffer == null || size > buffer.remaining() || pending.size() >= MAX_PENDING)
            throw new IOException("Decoder capacity exceeded");
        buffer.put(data, 0, size);
        return registerSample();
    }

    // Never publish a speculative picture until the guest submitted the
    // identical access unit. A queued picture has no guest token before this.
    long matchSample(byte[] queued) throws IOException {
        if (!aerial || size <= 0 || queued == null || !pending.isEmpty())
            throw new IOException("Unexpected Aerial sample");
        if (size != queued.length)
            throw new IOException("Aerial sample " + (submitted + 1) + ": expected " + queued.length + ", got " + size);
        for (int i = 0; i < size; i++)
            if (data[i] != queued[i]) throw new IOException("Aerial sample changed");
        return registerSample();
    }

    // Return the first VCL NAL header. Non-VCL prefixes don't describe
    // the picture. The low three bits are nuh_temporal_id_plus1.
    static int pictureHeader(ByteBuffer sample) throws IOException {
        for (int i = sample.position(); i + 5 <= sample.limit(); i++) {
            if (sample.get(i) != 0 || sample.get(i + 1) != 0 || sample.get(i + 2) != 1) continue;
            int first = sample.get(i + 3) & 255, second = sample.get(i + 4) & 255;
            int type = first >> 1 & 63;
            if ((first & 0x81) != 0 || (second & 0xf8) != 0 || (second & 7) == 0)
                throw new IOException("Bad HEVC layer header");
            if (type < 32) return first << 8 | second;
        }
        throw new IOException("No HEVC picture");
    }

    // The closing IDR in some Aerial movies carries the highest temporal
    // id. Decoders can then discard its lower-layer RADL pictures, leaving
    // the synchronous client waiting forever. Only adjust the decoder's
    // input copy. Keep the original bytes for matching the guest sample.
    static void normalizeIdr(ByteBuffer input) {
        for (int i = 0; i + 5 <= input.position(); i++) {
            if (input.get(i) != 0 || input.get(i + 1) != 0 || input.get(i + 2) != 1) continue;
            int type = input.get(i + 3) >> 1 & 63;
            if (type == 19 || type == 20) input.put(i + 4, (byte) 1);
        }
    }

    static int temporalLimit(ByteBuffer csd, int fps, int target) throws IOException {
        if (fps <= 0 || fps > 480 || target <= 0) throw new IOException("Bad Aerial frame rate");
        int layers = 0;
        for (int i = csd.position(); i + 6 <= csd.limit(); i++) {
            if (csd.get(i) == 0 && csd.get(i + 1) == 0 && csd.get(i + 2) == 1
                    && (csd.get(i + 3) & 0x7e) == 66) { // SPS
                layers = 1 + ((csd.get(i + 5) >> 1) & 7);
                break;
            }
        }
        if (layers < 1 || layers > 7) throw new IOException("Bad Aerial layer count");
        // The high-rate Aerial MOV uses a dyadic hierarchy. Keep whole
        // temporal layers, without assigning new times to any retained frame.
        while (fps > target && layers > 1 && (fps & 1) == 0) {
            fps /= 2;
            layers--;
        }
        if (fps > target) throw new IOException("Unsupported Aerial temporal hierarchy");
        return layers;
    }

    private long registerSample() {
        size = -1;
        long pts = ++submitted * 1000;
        pending.add(pts);
        return pts;
    }

    long submitted() { return submitted; }

    // 旧帧迟到时仍要等当前请求的帧，播放器可能在回调前不再送包。
    boolean awaitingLatest() { return pending.contains(submitted * 1000); }

    // A Mac client can wait for its only outstanding picture before sending
    // more input. Keep that reply open through transient TRY_AGAIN_LATERs.
    // A codec reordering B frames may actually need more input, so the wait
    // must end. Once the client has queued more pictures, allow pipelining
    // up to the lead limit. A negative timeout ends this reply.
    long hevcWaitUs(long elapsedMs, boolean tryAgain) {
        int depth = pending.size();
        long remaining = (depth == 1 ? 250 : 18) - elapsedMs;
        if (depth == 0 || remaining <= 0) return -1;
        if (depth > 1 && depth < 12) return tryAgain ? -1 : 0;
        return Math.min(remaining, 10) * 1000;
    }

    int takeTag(long pts) throws IOException {
        // B 帧可能改变输出顺序，按原时间戳找回 tag，禁止重复回传。
        if (!pending.remove(pts)) throw new IOException("Unmatched output timestamp");
        return (int) (pts / 1000);
    }

    static int carPlayBitrate(int w, int h) {
        long target = (long) w * h * 4L;
        if (target < 2_500_000L) return 2_500_000;
        if (target > 5_500_000L) return 5_500_000;
        return (int) target;
    }

    static long nextCarPlayPtsUs(long lastPtsUs, long elapsedUs) {
        long delta = elapsedUs;
        if (delta < 1_000L) delta = 1_000L;
        else if (delta > 250_000L) delta = 250_000L;
        return lastPtsUs + delta;
    }

    void checkReply(boolean outputEos, boolean decodeOrder) throws IOException {
        // 按解码顺序出帧时，空回复会让等待回调的播放器和等下一包的线程相互等待。
        if (decodeOrder && size != 0 && awaitingLatest())
            throw new IOException("Timed out waiting for the current AVC picture");
        if (outputEos != (size == 0) || (outputEos && !pending.isEmpty()))
            throw new IOException("Incomplete video drain");
    }
}
