package com.screenchip.app;

/**
 * Reed-Solomon RS(255, 223) over GF(2^8)。
 * 参数与 Python reedsolo 的默认 RSCodec(nsym=32) 完全一致：本原多项式 0x11d、生成元 2、fcr = 0。
 * 码字布局：前 223 字节为数据，后 32 字节为校验（系统码）。
 */
public final class RS {
    public static final int NSYM = 32;
    public static final int K = 223;
    public static final int N = 255;

    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];
    /** 生成多项式 g(x) = prod_{i=0}^{31} (x - alpha^i)，GEN[0] 是最高次项系数 1。 */
    private static final int[] GEN = new int[NSYM + 1];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if (x >= 256) x ^= 0x11d;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
        int[] g = new int[]{1};
        for (int i = 0; i < NSYM; i++) g = polyMul(g, new int[]{1, EXP[i]});
        System.arraycopy(g, 0, GEN, 0, NSYM + 1);
    }

    private RS() {
    }

    static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    /** 多项式乘法，系数按最高次项在前排列。 */
    private static int[] polyMul(int[] p, int[] q) {
        int[] r = new int[p.length + q.length - 1];
        for (int i = 0; i < p.length; i++) {
            if (p[i] == 0) continue;
            for (int j = 0; j < q.length; j++) {
                if (q[j] == 0) continue;
                r[i + j] ^= gfMul(p[i], q[j]);
            }
        }
        return r;
    }

    /**
     * 编码一块：data 长度须为 K=223（不足由调用方在尾部补 0）。
     * 返回 255 字节码字 = data(223) || parity(32)。
     */
    public static byte[] encodeBlock(byte[] data, int off) {
        int[] rem = new int[NSYM];
        for (int i = 0; i < K; i++) {
            int fb = (data[off + i] & 0xff) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, NSYM - 1);
            rem[NSYM - 1] = 0;
            if (fb != 0) {
                for (int j = 0; j < NSYM; j++) rem[j] ^= gfMul(GEN[j + 1], fb);
            }
        }
        byte[] out = new byte[N];
        System.arraycopy(data, off, out, 0, K);
        for (int j = 0; j < NSYM; j++) out[K + j] = (byte) rem[j];
        return out;
    }

    /**
     * 分块 RS 编码（与 camcodec.rs_encode 一致）：每 223 字节一块，最后一块尾部补 0，
     * 每块输出 255 字节。返回长度总是 255 的整数倍。
     */
    public static byte[] encode(byte[] data) {
        int nBlocks = (data.length + K - 1) / K;
        byte[] out = new byte[nBlocks * N];
        byte[] blk = new byte[K];
        for (int b = 0; b < nBlocks; b++) {
            java.util.Arrays.fill(blk, (byte) 0);
            int len = Math.min(K, data.length - b * K);
            System.arraycopy(data, b * K, blk, 0, len);
            System.arraycopy(encodeBlock(blk, 0), 0, out, b * N, N);
        }
        return out;
    }

    // ============================================================ 解码
    private static int gfInv(int a) {
        if (a == 0) throw new ArithmeticException("inv(0)");
        return EXP[255 - LOG[a]];
    }

    private static int gfPow(int a, int e) {
        if (e == 0) return 1;
        if (a == 0) return 0;
        return EXP[(LOG[a] * e) % 255];
    }

    /**
     * 解码一块 255 字节码字（最多纠 NSYM/2 = 16 字节错误）。
     * 成功返回 223 字节数据；错误太多 / 定位失败 / 校验不过返回 null。与 reedsolo 的 decode 结果一致。
     */
    public static byte[] decodeBlock(byte[] cw, int off) {
        int[] s = new int[NSYM];
        boolean allZero = true;
        for (int i = 0; i < NSYM; i++) {
            int x = EXP[i];                       // 根 alpha^i（fcr = 0）
            int v = 0;
            for (int j = 0; j < N; j++) v = gfMul(v, x) ^ (cw[off + j] & 0xff);
            s[i] = v;
            if (v != 0) allZero = false;
        }
        if (allZero) return java.util.Arrays.copyOfRange(cw, off, off + K);

        // Berlekamp–Massey（C 升幂：C[0]=1）
        int[] C = new int[NSYM + 1];
        int[] B = new int[NSYM + 1];
        C[0] = 1;
        B[0] = 1;
        int L = 0, m = 1, b = 1;
        for (int n = 0; n < NSYM; n++) {
            int d = s[n];
            for (int i = 1; i <= L; i++) d ^= gfMul(C[i], s[n - i]);
            if (d == 0) {
                m++;
                continue;
            }
            int[] T = C.clone();
            int coef = gfMul(d, gfInv(b));
            for (int i = 0; i + m <= NSYM; i++) {
                if (B[i] != 0) C[i + m] ^= gfMul(coef, B[i]);
            }
            if (2 * L <= n) {
                L = n + 1 - L;
                B = T;
                b = d;
                m = 1;
            } else {
                m++;
            }
        }
        if (L * 2 > NSYM) return null;

        // Chien 搜索
        int[] errPos = new int[L];
        int ec = 0;
        for (int j = 0; j < N; j++) {
            int p = (N - 1 - j) % 255;
            int xinv = EXP[(255 - p) % 255];
            int v = 0;
            for (int i = L; i >= 0; i--) v = gfMul(v, xinv) ^ C[i];
            if (v == 0) {
                if (ec >= L) return null;
                errPos[ec++] = j;
            }
        }
        if (ec != L) return null;

        // 错误值多项式 Ω(x) = S(x)·C(x) mod x^NSYM
        int[] omega = new int[NSYM];
        for (int i = 0; i < NSYM; i++) {
            int v = 0;
            for (int k = 0; k <= i && k <= L; k++) v ^= gfMul(C[k], s[i - k]);
            omega[i] = v;
        }

        byte[] cw2 = java.util.Arrays.copyOfRange(cw, off, off + N);
        for (int e = 0; e < L; e++) {
            int j = errPos[e];
            int p = (N - 1 - j) % 255;
            int X = EXP[p];
            int xinv = EXP[(255 - p) % 255];
            int om = 0;
            for (int i = NSYM - 1; i >= 0; i--) om = gfMul(om, xinv) ^ omega[i];
            int cd = 0;
            for (int i = 1; i <= L; i += 2) cd ^= gfMul(C[i], gfPow(xinv, i - 1));
            if (cd == 0) return null;
            int mag = gfMul(X, gfMul(om, gfInv(cd)));
            cw2[j] ^= (byte) mag;
        }
        // 复核伴随式
        for (int i = 0; i < NSYM; i++) {
            int x = EXP[i];
            int v = 0;
            for (int j = 0; j < N; j++) v = gfMul(v, x) ^ (cw2[j] & 0xff);
            if (v != 0) return null;
        }
        return java.util.Arrays.copyOfRange(cw2, 0, K);
    }

    /** 解码整段码字（255 的整数倍）→ 拼接后的 k*块数 字节；任一块失败返回 null。 */
    public static byte[] decode(byte[] coded) {
        int nBlocks = coded.length / N;
        if (nBlocks == 0 || coded.length % N != 0) return null;
        byte[] out = new byte[nBlocks * K];
        for (int b = 0; b < nBlocks; b++) {
            byte[] d = decodeBlock(coded, b * N);
            if (d == null) return null;
            System.arraycopy(d, 0, out, b * K, K);
        }
        return out;
    }
}
