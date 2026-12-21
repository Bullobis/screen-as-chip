package com.screenchip.app;

import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * 相机帧解码器（纯 Java，无 OpenCV）：把相机 YUV 帧的 Y 平面（灰度）当输入，解出协议 v2 的一帧。
 *
 * 流程：
 *   1. Otsu 阈值二值化 -> 亮像素边界点（亮且有暗邻居）-> 极值点当粗四角
 *   2. 四条边各自用边界点做 PCA 直线拟合 -> 相邻边交点 = 亚像素四角（外扩 0.5 px 到白框真实外边界）
 *   3. 四角 -> 单应性矩阵 H（把“白框盒子坐标 (u,v)” 透视映射到相机像素），可容忍旋转 + 俯仰
 *   4. 盲同步：枚举 cols（64 .. 白框边长）-> 采第 0 行 128 位帧头 -> 校验 magic/tag/cols/rows/len
 *   5. 逐格 5 点十字均值 -> 21×21 滑窗局部白/黑归一化 -> 取比特 -> CRC32 校验
 * 列数、行数、几何都在帧头里，编码端选什么格子、什么分辨率都能自动适配。
 */
public final class CamDecoder {

    public static final class Frame {
        public final int idx, n;
        public final byte[] coded;

        Frame(int idx, int n, byte[] coded) {
            this.idx = idx;
            this.n = n;
            this.coded = coded;
        }
    }

    private int w, h;
    private byte[] y;
    private boolean[] mask;
    private int[] bx, by;
    private int nb;
    private float[] grid, vmax, vmin, hmax, hmin;
    private final int[] hist = new int[256];
    private final float[] tmp = new float[128];
    /** H: 盒子坐标 (u,v) -> 相机像素 (x,y)。 */
    private double m00, m01, m02, m10, m11, m12, m20, m21;

    /** v1.7 诊断：上一次 decode() 返回 null 的原因（成功时为空串）。便于在界面上告诉用户卡在哪一步。 */
    public String why = "";
    /** 上一次成功同步到的帧号/总帧数（未同步为 -1）。 */
    public int lastIdx = -1, lastN = -1;

    public static int otsu(int[] hist) {
        long total = 0;
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            total += hist[i];
            sum += (double) i * hist[i];
        }
        if (total == 0) return 128;
        double sumB = 0, varMax = -1;
        long wB = 0;
        int thr = 128;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) continue;
            long wF = total - wB;
            if (wF == 0) break;
            sumB += (double) t * hist[t];
            double mB = sumB / wB, mF = (sum - sumB) / wF;
            double var = (double) wB * wF * (mB - mF) * (mB - mF);
            if (var > varMax) {
                varMax = var;
                thr = t;
            }
        }
        return thr;
    }

    private float sample(float fx, float fy) {
        if (fx < 0) fx = 0;
        if (fy < 0) fy = 0;
        if (fx > w - 1.001f) fx = w - 1.001f;
        if (fy > h - 1.001f) fy = h - 1.001f;
        int x0 = (int) fx, y0 = (int) fy;
        float ax = fx - x0, ay = fy - y0;
        int i = y0 * w + x0;
        float a = y[i] & 0xff, b = y[i + 1] & 0xff, c = y[i + w] & 0xff, d = y[i + w + 1] & 0xff;
        return (a * (1 - ax) + b * ax) * (1 - ay) + (c * (1 - ax) + d * ax) * ay;
    }

    /** 盒子坐标 (u,v) -> 图像坐标采样。 */
    private float sampleUV(double u, double v) {
        double den = m20 * u + m21 * v + 1.0;
        if (den < 1e-9) den = 1e-9;
        return sample((float) ((m00 * u + m01 * v + m02) / den), (float) ((m10 * u + m11 * v + m12) / den));
    }

    private static int bitsToInt(float[] v, int from, int n, float mid) {
        int r = 0;
        for (int i = 0; i < n; i++) r = (r << 1) | (v[from + i] > mid ? 1 : 0);
        return r;
    }

    /** 解 8×8 线性方程组（高斯消元，列主元）。返回 null 表示奇异。 */
    private static double[] solve8(double[][] a) {
        int n = 8;
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) System.arraycopy(a[i], 0, m[i], 0, n + 1);
        for (int col = 0; col < n; col++) {
            int piv = col;
            for (int r = col + 1; r < n; r++) if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            if (Math.abs(m[piv][col]) < 1e-12) return null;
            double[] t = m[col];
            m[col] = m[piv];
            m[piv] = t;
            double d = m[col][col];
            for (int c = col; c <= n; c++) m[col][c] /= d;
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                double f = m[r][col];
                if (f == 0) continue;
                for (int c = col; c <= n; c++) m[r][c] -= f * m[col][c];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }

    /** 四点对应 (0,0)->p0, (bw,0)->p1, (bw,bh)->p2, (0,bh)->p3 求单应性 H。 */
    private boolean setHomography(double bw, double bh, double[] px, double[] py) {
        double[][] src = {{0, 0}, {bw, 0}, {bw, bh}, {0, bh}};
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double u = src[i][0], v = src[i][1], x = px[i], yy = py[i];
            int r = 2 * i;
            Arrays.fill(a[r], 0);
            Arrays.fill(a[r + 1], 0);
            a[r][0] = u; a[r][1] = v; a[r][2] = 1;
            a[r][6] = -u * x; a[r][7] = -v * x; a[r][8] = x;
            a[r + 1][3] = u; a[r + 1][4] = v; a[r + 1][5] = 1;
            a[r + 1][6] = -u * yy; a[r + 1][7] = -v * yy; a[r + 1][8] = yy;
        }
        double[] s = solve8(a);
        if (s == null) return false;
        m00 = s[0]; m01 = s[1]; m02 = s[2];
        m10 = s[3]; m11 = s[4]; m12 = s[5];
        m20 = s[6]; m21 = s[7];
        return true;
    }

    /**
     * 解码一帧。yPlane 是 w*h 的灰度（Y 通道，行距已压平）。识别不到返回 null。
     */
    public Frame decode(byte[] yPlane, int width, int height) {
        this.y = yPlane;
        this.w = width;
        this.h = height;
        why = "";
        lastIdx = -1;
        lastN = -1;
        final int nPix = w * h;

        // 1) Otsu 阈值（抽样统计）
        Arrays.fill(hist, 0);
        for (int yy = 0; yy < h; yy += 4) {
            int row = yy * w;
            for (int xx = 0; xx < w; xx += 4) hist[y[row + xx] & 0xff]++;
        }
        int thr = otsu(hist);

        // 2) 亮掩码 + 边界点
        if (mask == null || mask.length != nPix) mask = new boolean[nPix];
        int cnt = 0;
        for (int i = 0; i < nPix; i++) {
            boolean b = (y[i] & 0xff) > thr;
            mask[i] = b;
            if (b) cnt++;
        }
        if (cnt < 0.02 * nPix || cnt > 0.96 * nPix) {
            why = "画面亮区占比异常（" + (cnt * 100 / Math.max(1, nPix)) + "%）：白框没完整入画，或环境太暗/太亮";
            return null;
        }
        int cap = Math.max(4096, (int) (8.0 * Math.sqrt(cnt)));
        if (bx == null || bx.length < cap) {
            bx = new int[cap];
            by = new int[cap];
        }
        nb = 0;
        for (int yy = 0; yy < h; yy++) {
            int row = yy * w;
            for (int xx = 0; xx < w; xx++) {
                if (!mask[row + xx]) continue;
                boolean edge = xx == 0 || yy == 0 || xx == w - 1 || yy == h - 1
                        || !mask[row + xx - 1] || !mask[row + xx + 1]
                        || !mask[row - w + xx] || !mask[row + w + xx];
                if (edge) {
                    if (nb == bx.length) {
                        bx = Arrays.copyOf(bx, nb * 2);
                        by = Arrays.copyOf(by, nb * 2);
                    }
                    bx[nb] = xx;
                    by[nb] = yy;
                    nb++;
                }
            }
        }
        if (nb < 200) {
            why = "找不到白色定位框的边界（画面太糊、白框太小或被遮挡）";
            return null;
        }

        // 3) 粗四角：边界点里 x+y / x−y 的极值
        int tlI = 0, trI = 0, brI = 0, blI = 0;
        int tlS = Integer.MAX_VALUE, brS = -1, trD = Integer.MIN_VALUE, blD = Integer.MAX_VALUE;
        for (int i = 0; i < nb; i++) {
            int s = bx[i] + by[i], d = bx[i] - by[i];
            if (s < tlS) { tlS = s; tlI = i; }
            if (s > brS) { brS = s; brI = i; }
            if (d > trD) { trD = d; trI = i; }
            if (d < blD) { blD = d; blI = i; }
        }
        double[] qx = {bx[tlI], bx[trI], bx[brI], bx[blI]};
        double[] qy = {by[tlI], by[trI], by[brI], by[blI]};

        // 4) 每条边：用靠近该边的边界点做 PCA 直线拟合
        double[] lpx = new double[4], lpy = new double[4], ldx = new double[4], ldy = new double[4];
        for (int e = 0; e < 4; e++) {
            int a = e, b = (e + 1) & 3;
            double ax = qx[a], ay = qy[a];
            double ex = qx[b] - ax, ey = qy[b] - ay;
            double L = Math.hypot(ex, ey);
            if (L < 30) {
                why = "白框某条边太短（白框没拍全或太小）";
                return null;
            }
            ex /= L;
            ey /= L;
            double sxx = 0, sxy = 0, syy = 0, mx = 0, my = 0;
            int k = 0;
            for (int i = 0; i < nb; i++) {
                double rx = bx[i] - ax, ry = by[i] - ay;
                double t = rx * ex + ry * ey;
                double nn = Math.abs(rx * ey - ry * ex);
                if (t < 0.04 * L || t > 0.96 * L || nn > 2.0) continue;   // 2 px：只收最外圈边界点（cell=1 时白框仅 4 px 厚，内侧边界点不能混进来）
                mx += rx;
                my += ry;
                sxx += rx * rx;
                sxy += rx * ry;
                syy += ry * ry;
                k++;
            }
            if (k < 30) {
                why = "白框边线拟合失败（边界点不足，画面糊或干扰亮斑太多）";
                return null;
            }
            mx /= k;
            my /= k;
            double cxx = sxx / k - mx * mx, cxy = sxy / k - mx * my, cyy = syy / k - my * my;
            double ang = 0.5 * Math.atan2(2 * cxy, cxx - cyy);
            lpx[e] = ax + mx;
            lpy[e] = ay + my;
            ldx[e] = Math.cos(ang);
            ldy[e] = Math.sin(ang);
        }
        // 相邻边交点 = 角点（白框最外圈亮像素的中心）
        for (int i = 0; i < 4; i++) {
            int e1 = (i + 3) & 3, e2 = i;
            double det = ldx[e1] * (-ldy[e2]) - (-ldx[e2]) * ldy[e1];
            if (Math.abs(det) < 1e-9) {
                why = "白框四角求交失败（相邻边几乎平行）";
                return null;
            }
            double rx = lpx[e2] - lpx[e1], ry = lpy[e2] - lpy[e1];
            double t = (rx * (-ldy[e2]) - (-ldx[e2]) * ry) / det;
            qx[i] = lpx[e1] + ldx[e1] * t;
            qy[i] = lpy[e1] + ldy[e1] * t;
        }
        // 外扩 0.5 px 到白框真实外边界
        double uhx = qx[1] - qx[0], uhy = qy[1] - qy[0];
        double lu = Math.hypot(uhx, uhy);
        if (lu < 30) {
            why = "白框太小（宽度不足 30 相机像素）";
            return null;
        }
        uhx /= lu;
        uhy /= lu;
        double uvx = qx[3] - qx[0], uvy = qy[3] - qy[0];
        double lv = Math.hypot(uvx, uvy);
        if (lv < 30) {
            why = "白框太小（高度不足 30 相机像素）";
            return null;
        }
        uvx /= lv;
        uvy /= lv;
        double bw = 0.5 * (Math.hypot(qx[1] - qx[0], qy[1] - qy[0]) + Math.hypot(qx[2] - qx[3], qy[2] - qy[3])) + 1.0;
        double bh = 0.5 * (Math.hypot(qx[3] - qx[0], qy[3] - qy[0]) + Math.hypot(qx[2] - qx[1], qy[2] - qy[1])) + 1.0;
        if (bw < 120 || bh < 60 || bw > 20000) {
            why = "白框尺寸异常（" + (int) bw + "×" + (int) bh + " px）：太小或没拍全";
            return null;
        }
        double[] px = new double[4], py = new double[4];
        px[0] = qx[0] - 0.5 * uhx - 0.5 * uvx;
        py[0] = qy[0] - 0.5 * uhy - 0.5 * uvy;
        px[1] = qx[1] + 0.5 * uhx - 0.5 * uvx;
        py[1] = qy[1] + 0.5 * uhy - 0.5 * uvy;
        px[2] = qx[2] + 0.5 * uhx + 0.5 * uvx;
        py[2] = qy[2] + 0.5 * uhy + 0.5 * uvy;
        px[3] = qx[3] - 0.5 * uhx + 0.5 * uvx;
        py[3] = qy[3] - 0.5 * uhy + 0.5 * uvy;
        if (!setHomography(bw, bh, px, py)) {
            why = "透视拉正（单应性）求解失败：四角定位不可靠";
            return null;
        }

        // 5) 盲同步
        int cols = -1, rows = -1, idx = -1, n = -1, len = -1, crc = 0;
        double pxr = 0, pyr = 0;
        int cMax = (int) bw;
        if (cMax > 4095 - 20) cMax = 4095 - 20;
        double ratio = bh / bw;
        for (int cc = 64; cc <= cMax; cc++) {
            double p = bw / (cc + 20);
            int rr = (int) Math.round(ratio * (cc + 20)) - 20;
            if (rr < 32 || rr > 4095) continue;
            double v0 = 10.5 * p;
            float lo = 1e9f, hi = -1e9f;
            for (int i = 0; i < 128; i++) {
                float v = sampleUV((10.5 + i) * p, v0);
                tmp[i] = v;
                if (v < lo) lo = v;
                if (v > hi) hi = v;
            }
            if (hi - lo < 40) continue;
            float mid = (hi + lo) * 0.5f;
            if (bitsToInt(tmp, 0, 16, mid) != FrameCodec.MAGIC) continue;
            if (bitsToInt(tmp, 120, 8, mid) != FrameCodec.TAG) continue;
            int hIdx = bitsToInt(tmp, 16, 8, mid);
            int hN = bitsToInt(tmp, 24, 8, mid);
            long hLen = bitsToInt(tmp, 32, 32, mid) & 0xffffffffL;
            int hCrc = bitsToInt(tmp, 64, 32, mid);
            int hCols = bitsToInt(tmp, 96, 12, mid);
            int hRows = bitsToInt(tmp, 108, 12, mid);
            if (hCols != cc || hRows < 32 || hRows > 4095) continue;
            if (hN < 1 || hN > 64 || hIdx >= hN) continue;
            if (hLen <= 0 || hLen + 128 > (long) hCols * hRows) continue;
            cols = hCols;
            rows = hRows;
            idx = hIdx;
            n = hN;
            len = (int) hLen;
            crc = hCrc;
            pxr = bw / (cols + 20.0);
            pyr = bh / (rows + 20.0);
            break;
        }
        if (cols < 0) {
            why = "帧头盲同步失败：网格像素没拍清（压缩太糊/距离太远/失焦），或白框没有占满画面";
            return null;
        }
        lastIdx = idx;
        lastN = n;

        // 6) 逐格采样（5 点十字均值）
        int nCell = rows * cols;
        if (grid == null || grid.length < nCell) grid = new float[nCell];
        boolean cross = Math.min(pxr, pyr) >= 3.2;
        float fx = (float) (0.22 * pxr), fy = (float) (0.22 * pyr);
        for (int r = 0; r < rows; r++) {
            double v = (10.5 + r) * pyr;
            int base = r * cols;
            for (int c = 0; c < cols; c++) {
                double u = (10.5 + c) * pxr;
                float s = sampleUV(u, v);
                if (cross) {
                    s += sampleUV(u + fx, v) + sampleUV(u - fx, v) + sampleUV(u, v + fy) + sampleUV(u, v - fy);
                    s /= 5f;
                }
                grid[base + c] = s;
            }
        }

        // 7) 局部归一化：滑窗 21×21 的 max/min（可分离）
        if (hmax == null || hmax.length < nCell) {
            hmax = new float[nCell];
            hmin = new float[nCell];
            vmax = new float[nCell];
            vmin = new float[nCell];
        }
        final int WIN = 10;
        for (int c = 0; c < cols; c++) {
            for (int r = 0; r < rows; r++) {
                int r0 = Math.max(0, r - WIN), r1 = Math.min(rows - 1, r + WIN);
                float mx = -1e9f, mn = 1e9f;
                for (int rr = r0; rr <= r1; rr++) {
                    float v = grid[rr * cols + c];
                    if (v > mx) mx = v;
                    if (v < mn) mn = v;
                }
                vmax[r * cols + c] = mx;
                vmin[r * cols + c] = mn;
            }
        }
        for (int r = 0; r < rows; r++) {
            int base = r * cols;
            for (int c = 0; c < cols; c++) {
                int c0 = Math.max(0, c - WIN), c1 = Math.min(cols - 1, c + WIN);
                float mx = -1e9f, mn = 1e9f;
                for (int cc = c0; cc <= c1; cc++) {
                    float v = vmax[base + cc];
                    if (v > mx) mx = v;
                    v = vmin[base + cc];
                    if (v < mn) mn = v;
                }
                hmax[base + c] = mx;
                hmin[base + c] = mn;
            }
        }

        // 8) 取比特（只取 帧头 + 载荷）
        int nBits = 128 + len;
        byte[] data = new byte[(len + 7) / 8];
        int bi = 0;
        for (int r = 0; r < rows && bi < nBits; r++) {
            int base = r * cols;
            for (int c = 0; c < cols && bi < nBits; c++, bi++) {
                if (bi < 128) continue;
                boolean bit = grid[base + c] > (hmin[base + c] + hmax[base + c]) * 0.5f;
                if (bit) {
                    int k = bi - 128;
                    data[k >> 3] |= (byte) (0x80 >>> (k & 7));
                }
            }
        }
        CRC32 cc32 = new CRC32();
        cc32.update(data, 0, data.length);
        if ((int) cc32.getValue() != crc) {
            why = "帧 " + (idx + 1) + "/" + n + " 的载荷 CRC 校验失败（画面模糊、抖动或视频压缩过度）";
            return null;
        }
        return new Frame(idx, n, data);
    }
}