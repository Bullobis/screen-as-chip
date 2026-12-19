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

    /** 打包文件清单：与 manifest.pack 一致。 */
    public static byte[] packManifest(String name, byte[] data) {
        byte[] nb = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] out = new byte[6 + nb.length + 4 + 32 + data.length];
        int p = 0;
        out[p++] = 'S';
        out[p++] = 'C';
        out[p++] = '1';
        out[p++] = 0;
        out[p++] = (byte) (nb.length & 0xff);
        out[p++] = (byte) ((nb.length >> 8) & 0xff);
        System.arraycopy(nb, 0, out, p, nb.length);
        p += nb.length;
        out[p++] = (byte) (data.length & 0xff);
        out[p++] = (byte) ((data.length >> 8) & 0xff);
        out[p++] = (byte) ((data.length >> 16) & 0xff);
        out[p++] = (byte) ((data.length >>> 24) & 0xff);
        System.arraycopy(sha256(data), 0, out, p, 32);
        p += 32;
        System.arraycopy(data, 0, out, p, data.length);
        return out;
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
        byte[] payload = packManifest(name, data);
        int n = (payload.length + g.kData - 1) / g.kData;
        if (n > MAX_FRAMES) throw new IllegalArgumentException("文件太大：这个格子大小下最多 "
                + maxDataBytes(name, g) + " 字节");
        List<byte[]> frames = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int off = i * g.kData;
            int len = Math.min(g.kData, payload.length - off);
            // 注意：与 Python 一致——最后一帧只对实际有的数据分块（块数 = ceil(len/223)）。
            frames.add(RS.encode(Arrays.copyOfRange(payload, off, off + len)));
        }
        return new Encoded(name, g, data.length, payload.length, frames);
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

    /** 解析并校验清单 blob（"SC1\0"+u16 名长+名(UTF-8)+u32 数据长+sha256(32)+数据）；失败返回 null。 */
    public static Manifest unpackManifest(byte[] blob) {
        try {
            if (blob == null || blob.length < 4 + 2 + 4 + 32) return null;
            if (blob[0] != 'S' || blob[1] != 'C' || blob[2] != '1' || blob[3] != 0) return null;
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
            if (dl < 0 || p + dl > blob.length) return null;
            byte[] data = Arrays.copyOfRange(blob, p, p + (int) dl);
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
