package com.screenchip.app;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;

/**
 * 屏幕帧编码器（协议 v2，纯 Java，与桌面 Python 的 screenlink.py 逐字节兼容）。
 *
 * 几何跟着屏幕原生像素走：给定屏幕像素 W×H 和格子边长 cell（屏幕像素），
 *   cols = W / cell - 32，rows = H / cell - 32
 *   外黑边 6格 | 白框 4格 | 黑隔断 6格 | 数据格（cell×cell 屏幕像素 = 1 bit）| 对称
 * 1920×1080 + cell=4 时恰好退化为 v1 的 448×238 格布局。
 *
 * 帧头 128 bit：magic(16)=0xC0DE, idx(8), n_frames(8), payload_bits(32), crc32(32),
 *               cols(12), rows(12), tag(8)=0xA2；随后载荷比特（RS 码字），再随机填充。
 * 载荷 = 分块 RS(255,223) 码字；每帧块数 = (rows*cols - 128)/8 / 255，有效数据 = 块数×223。
 * 文件清单："SC1\0" + u16 名长 + 文件名(UTF-8) + u32 数据长 + sha256(32) + 数据。
 */
public final class FrameCodec {
    public static final int MAGIC = 0xC0DE;
    public static final int TAG = 0xA2;
    public static final int HDR_BITS = 128;
    public static final int U_MARGIN = 6, U_BORDER = 4, U_GAP = 6;
    public static final int U_INNER = U_MARGIN + U_BORDER + U_GAP;   // 16 格
    public static final int MAX_FRAMES = 16;
    public static final int WHITE = 0xFFFFFFFF;
    public static final int BLACK = 0xFF000000;

    private FrameCodec() {
    }

    /** 某个屏幕像素尺寸 + 格子边长对应的整套几何与容量。 */
    public static final class Geom {
        public final int canvasW, canvasH, cell, cols, rows;
        public final int usedW, usedH, xOff, yOff;
        public final int capBytes, nBlocks, kData;

        public Geom(int W, int H, int cell) {
            this.canvasW = W;
            this.canvasH = H;
            this.cell = cell;
            this.cols = W / cell - 32;
            this.rows = H / cell - 32;
            if (cols < 128 || rows < 32) throw new IllegalArgumentException("屏幕太小，放不下网格");
            this.usedW = (cols + 32) * cell;
            this.usedH = (rows + 32) * cell;
            this.xOff = (W - usedW) / 2;
            this.yOff = (H - usedH) / 2;
            this.capBytes = (rows * cols - HDR_BITS) / 8;
            this.nBlocks = capBytes / RS.N;
            this.kData = nBlocks * RS.K;
        }

        public String summary() {
            return "屏幕 " + canvasW + "×" + canvasH + " px · 格子 " + cell + " px · 网格 "
                    + cols + "×" + rows + " · " + kData + " B/帧（" + nBlocks + " 块 RS）";
        }
    }

    public static int manifestOverhead(String name) {
        return 4 + 2 + name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 4 + 32;
    }

    /** 该几何下允许的最大文件字节数（最多 MAX_FRAMES 帧）。 */
    public static int maxDataBytes(String name, Geom g) {
        return MAX_FRAMES * g.kData - manifestOverhead(name);
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static int crc32(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data, 0, data.length);
        return (int) c.getValue();
    }

    /** 清单/载荷打包信息（压缩选择结果）。 */
    public static final class Packed {
        public final byte[] payload;      // 整个清单 blob（SC1 或 SC2）
        public final int method;          // 0=原样(SC1) 1=DEFLATE(SC2)
        public final int rawBytes;        // 原始文件字节数
        public final int packedBytes;     // 压缩后的载荷字节数（method=0 时等于 rawBytes）

        Packed(byte[] payload, int method, int rawBytes, int packedBytes) {
            this.payload = payload;
            this.method = method;
            this.rawBytes = rawBytes;
            this.packedBytes = packedBytes;
        }
    }

    public static byte[] deflateRaw(byte[] data) {
        java.util.zip.Deflater d = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION, true);
        try {
            d.setInput(data);
            d.finish();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(Math.max(64, data.length / 2 + 16));
            byte[] buf = new byte[65536];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n > 0) bo.write(buf, 0, n);
                else if (d.needsInput()) break;
            }
            return bo.toByteArray();
        } finally {
            d.end();
        }
    }

    /** raw DEFLATE（RFC 1951，无 zlib 头，与 Python zlib.compressobj(9, DEFLATED, -15) 对应）。 */
    public static byte[] inflateRaw(byte[] src, int off, int len, int expectedLen) {
        if (expectedLen < 0 || expectedLen > (64 << 20) || len < 0 || off < 0 || off + len > src.length) return null;
        java.util.zip.Inflater inf = new java.util.zip.Inflater(true);
        try {
            inf.setInput(src, off, len);
            byte[] out = new byte[expectedLen];
            int total = 0;
            while (total < expectedLen) {
                int n = inf.inflate(out, total, expectedLen - total);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary() || inf.finished())) break;
                total += n;
            }
            // 解出的长度必须正好等于原始长度；内容对不对由外层 sha256 校验兜底
            return total == expectedLen ? out : null;
        } catch (Exception e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static void putU16(byte[] out, int p, int v) {
        out[p] = (byte) (v & 0xff);
        out[p + 1] = (byte) ((v >> 8) & 0xff);
    }

    private static void putU32(byte[] out, int p, int v) {
        out[p] = (byte) (v & 0xff);
        out[p + 1] = (byte) ((v >> 8) & 0xff);
        out[p + 2] = (byte) ((v >> 16) & 0xff);
        out[p + 3] = (byte) ((v >>> 24) & 0xff);
    }

    /**
     * 打包文件清单（与 manifest.pack 行为一致）：
     *   · 能压小（DEFLATE 后 + 12 字节仍小于原长）→ SC2 头 + 方法 1 + 原始长度 + 压缩长度 + 压缩数据；
     *   · 否则 → 旧格式 SC1 原样（与 v1.0~v1.2 接收端兼容）。
     * sha256 永远对原始数据计算。
     */
    public static Packed packPayload(String name, byte[] data) {
        byte[] nb = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] sha = sha256(data);
        byte[] comp = null;
        if (data.length > 64) {
            try {
                comp = deflateRaw(data);
            } catch (Exception ignored) {
                comp = null;
            }
        }
        if (comp != null && comp.length + 12 < data.length) {
            int total = 4 + 2 + nb.length + 4 + 32 + 1 + 4 + comp.length;
            byte[] out = new byte[total];
            int p = 0;
            out[p++] = 'S';
            out[p++] = 'C';
            out[p++] = '2';
            out[p++] = 0;
            putU16(out, p, nb.length);
            p += 2;
            System.arraycopy(nb, 0, out, p, nb.length);
            p += nb.length;
            putU32(out, p, data.length);
            p += 4;
            System.arraycopy(sha, 0, out, p, 32);
            p += 32;
            out[p++] = 1;                                   // method = DEFLATE
            putU32(out, p, comp.length);
            p += 4;
            System.arraycopy(comp, 0, out, p, comp.length);
            return new Packed(out, 1, data.length, comp.length);
        }
        byte[] out = new byte[6 + nb.length + 4 + 32 + data.length];
        int p = 0;
        out[p++] = 'S';
        out[p++] = 'C';
        out[p++] = '1';
        out[p++] = 0;
        putU16(out, p, nb.length);
        p += 2;
        System.arraycopy(nb, 0, out, p, nb.length);
        p += nb.length;
        putU32(out, p, data.length);
        p += 4;
        System.arraycopy(sha, 0, out, p, 32);
        p += 32;
        System.arraycopy(data, 0, out, p, data.length);
        return new Packed(out, 0, data.length, data.length);
    }

    /** 打包文件清单（自动选择是否压缩）；与 manifest.pack 一致。 */
    public static byte[] packManifest(String name, byte[] data) {
        return packPayload(name, data).payload;
    }

    /** 分帧结果。coded[i] 是第 i 帧的 RS 码字（前 n-1 帧满块，最后一帧按实际数据分块）。 */
    public static final class Encoded {
        public final String name;
        public final Geom geom;
        public final int dataBytes;
        public final int payloadBytes;
        public final List<byte[]> coded;

        Encoded(String name, Geom g, int dataBytes, int payloadBytes, List<byte[]> coded) {
            this.name = name;
            this.geom = g;
            this.dataBytes = dataBytes;
            this.payloadBytes = payloadBytes;
            this.coded = coded;
        }
    }

    /** 打包、切帧、逐帧 RS 编码（等价于 screenlink.encode）。 */
    public static Encoded encode(String name, byte[] data, Geom g) {
        return encodePayload(name, data, packManifest(name, data), g);
    }

    /** 已打包好的清单 blob → 切帧、逐帧 RS 编码。 */
    public static Encoded encodePayload(String name, byte[] data, byte[] payload, Geom g) {
        int n = (payload.length + g.kData - 1) / g.kData;
        if (n > MAX_FRAMES) throw new IllegalArgumentException("文件太大：这个格子大小下最多 "
                + maxDataBytes(name, g) + " 字节（已尝试 DEFLATE 压缩；文本/代码/JSON 等能压到 1/3 以下，"
                + "已压缩过的图片/视频/压缩包压不动——请直接选更小的文件，或把格子调小）");
        List<byte[]> frames = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int off = i * g.kData;
            int len = Math.min(g.kData, payload.length - off);
            // 注意：与 Python 一致——最后一帧只对实际有的数据分块（块数 = ceil(len/223)）。
            frames.add(RS.encode(Arrays.copyOfRange(payload, off, off + len)));
        }
        return new Encoded(name, g, data.length, payload.length, frames);
    }

    /**
     * 自动挑格子：从 cellWanted 往下逐档试（格子越小容量越大），返回第一档装得下的编码。
     * 都装不下（直到 1 px 格）抛 IllegalArgumentException。
     */
    public static Encoded encodeAuto(String name, byte[] data, int w, int h, int cellWanted) {
        byte[] payload = packManifest(name, data);
        String last = null;
        for (int c = Math.max(1, cellWanted); c >= 1; c--) {
            Geom g;
            try {
                g = new Geom(w, h, c);
            } catch (Exception e) {
                continue;
            }
            try {
                return encodePayload(name, data, payload, g);
            } catch (Exception e) {
                last = e.getMessage();
            }
        }
        throw new IllegalArgumentException(last != null ? last : "屏幕太小，放不下网格");
    }

    /** 写 MSB-first 的比特流。 */
    private static final class BitWriter {
        final byte[] buf;
        int pos = 0;

        BitWriter(int nBits) {
            buf = new byte[(nBits + 7) / 8];
        }

        void put(int value, int n) {
            for (int i = n - 1; i >= 0; i--) putBit((value >>> i) & 1);
        }

        void putBit(int b) {
            if (b != 0) buf[pos >> 3] |= (byte) (0x80 >>> (pos & 7));
            pos++;
        }

        void putBytes(byte[] data) {
            for (byte v : data) put(v & 0xff, 8);
        }

        int bit(int i) {
            return (buf[i >> 3] >>> (7 - (i & 7))) & 1;
        }
    }

    /** 生成第 idx 帧的完整比特流（帧头 + 载荷 + 随机填充），返回按格排列的 0/1 数组（rows*cols）。 */
    public static byte[] frameBits(byte[] coded, int idx, int nFrames, Geom g, int seed) {
        BitWriter bw = new BitWriter(g.rows * g.cols);
        bw.put(MAGIC, 16);
        bw.put(idx & 0xff, 8);
        bw.put(nFrames & 0xff, 8);
        bw.put(coded.length * 8, 32);
        bw.put(crc32(coded), 32);
        bw.put(g.cols, 12);
        bw.put(g.rows, 12);
        bw.put(TAG, 8);
        bw.putBytes(coded);
        Random rnd = new Random((seed + idx) * 0x9E3779B97F4A7C15L);
        while (bw.pos < g.rows * g.cols) bw.putBit(rnd.nextBoolean() ? 1 : 0);   // 填充：接收端只取前 128+len 位
        byte[] bits = new byte[g.rows * g.cols];
        for (int i = 0; i < bits.length; i++) bits[i] = (byte) bw.bit(i);
        return bits;
    }

    /** 把一帧画进 ARGB 像素数组（长度 canvasW*canvasH，由调用方复用）。 */
    public static void renderFrame(byte[] coded, int idx, int nFrames, Geom g, int[] px) {
        byte[] bits = frameBits(coded, idx, nFrames, g, 7);
        final int W = g.canvasW, cell = g.cell;
        Arrays.fill(px, BLACK);
        // 数据格
        int gx = 0;
        int dataX = g.xOff + U_INNER * cell, dataY = g.yOff + U_INNER * cell;
        for (int r = 0; r < g.rows; r++) {
            int y0 = dataY + r * cell;
            for (int c = 0; c < g.cols; c++, gx++) {
                if (bits[gx] == 0) continue;
                int x0 = dataX + c * cell;
                for (int dy = 0; dy < cell; dy++) {
                    int base = (y0 + dy) * W + x0;
                    for (int dx = 0; dx < cell; dx++) px[base + dx] = WHITE;
                }
            }
        }
        // 白色定位框（白框外沿矩形向内 4 格厚）
        int bx0 = g.xOff + U_MARGIN * cell, by0 = g.yOff + U_MARGIN * cell;
        int bx1 = g.xOff + g.usedW - U_MARGIN * cell, by1 = g.yOff + g.usedH - U_MARGIN * cell;
        int bw = U_BORDER * cell;
        for (int y = by0; y < by0 + bw; y++) Arrays.fill(px, y * W + bx0, y * W + bx1, WHITE);
        for (int y = by1 - bw; y < by1; y++) Arrays.fill(px, y * W + bx0, y * W + bx1, WHITE);
        for (int y = by0; y < by1; y++) {
            Arrays.fill(px, y * W + bx0, y * W + bx0 + bw, WHITE);
            Arrays.fill(px, y * W + bx1 - bw, y * W + bx1, WHITE);
        }
    }

    // ============================================================ 解码（接收端）
    /** 还原出的文件：文件名 + 数据（sha256 已校验）。 */
    public static final class Manifest {
        public final String name;
        public final byte[] data;

        Manifest(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }
    }

    /** 一帧码字（RS 码字）→ RS 纠错解码 → 载荷字节；失败返回 null。 */
    public static byte[] decodeCodedFrame(byte[] coded) {
        return RS.decode(coded);
    }

    /**
     * 解析并校验清单 blob（SC1 原样 / SC2 压缩，见 manifest.py）；sha256 对解出的原始数据校验；失败返回 null。
     */
    public static Manifest unpackManifest(byte[] blob) {
        try {
            if (blob == null || blob.length < 4 + 2 + 4 + 32) return null;
            if (blob[0] != 'S' || blob[1] != 'C' || blob[3] != 0) return null;
            int ver = blob[2];
            if (ver != '1' && ver != '2') return null;
            int p = 4;
            int nl = (blob[p] & 0xff) | ((blob[p + 1] & 0xff) << 8);
            p += 2;
            if (p + nl + 4 + 32 > blob.length) return null;
            String name = new String(blob, p, nl, java.nio.charset.StandardCharsets.UTF_8);
            p += nl;
            long dl = (blob[p] & 0xffL) | ((blob[p + 1] & 0xffL) << 8) | ((blob[p + 2] & 0xffL) << 16) | ((blob[p + 3] & 0xffL) << 24);
            p += 4;
            byte[] sha = Arrays.copyOfRange(blob, p, p + 32);
            p += 32;
            if (dl < 0 || dl > (64 << 20)) return null;
            byte[] data;
            if (ver == '1') {
                if (p + dl > blob.length) return null;
                data = Arrays.copyOfRange(blob, p, p + (int) dl);
            } else {
                if (p + 5 > blob.length) return null;
                int method = blob[p] & 0xff;
                long plen = (blob[p + 1] & 0xffL) | ((blob[p + 2] & 0xffL) << 8) | ((blob[p + 3] & 0xffL) << 16) | ((blob[p + 4] & 0xffL) << 24);
                p += 5;
                if (plen < 0 || p + plen > blob.length) return null;
                if (method == 0) {
                    if (plen < dl) return null;
                    data = Arrays.copyOfRange(blob, p, p + (int) dl);
                } else if (method == 1) {
                    data = inflateRaw(blob, p, (int) plen, (int) dl);
                    if (data == null) return null;
                } else {
                    return null;
                }
            }
            if (!Arrays.equals(sha, sha256(data))) return null;
            return new Manifest(name, data);
        } catch (Exception e) {
            return null;
        }
    }

    /** 收齐的若干帧码字（按帧号）→ 逐帧 RS 解码 → 拼成清单 blob → 解出文件名与数据。失败返回 null。 */
    public static Manifest assemble(java.util.Map<Integer, byte[]> codedFrames) {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < codedFrames.size(); i++) {
            byte[] c = codedFrames.get(i);
            if (c == null) return null;
            byte[] payload = decodeCodedFrame(c);
            if (payload == null) return null;
            bos.write(payload, 0, payload.length);   // 每块固定 223 字节（含尾零填充），清单头里自带数据长度
        }
        return unpackManifest(bos.toByteArray());
    }
}
