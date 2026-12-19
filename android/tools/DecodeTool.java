package com.screenchip.app;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;

/** 桌面校验工具（不进 APK）：用 APK 里的 CamDecoder 直接解一张 PGM 灰度图 / 原始 Y 平面。 */
public class DecodeTool {
    public static void main(String[] a) throws Exception {
        if (a.length < 2) {
            System.out.println("usage: DecodeTool pgm <file.pgm> [expected_coded.bin]");
            System.out.println("       DecodeTool raw <w> <h> <y.raw> [expected_coded.bin]");
            System.out.println("       DecodeTool photos <original_file> <photo1.pgm> [photo2.pgm ...]");
            return;
        }
        if (a[0].equals("photos")) {
            // 端到端：多张照片 -> CamDecoder 逐张解帧 -> FrameCodec.assemble -> 对比原文件
            byte[] orig = Files.readAllBytes(Paths.get(a[1]));
            CamDecoder dec = new CamDecoder();
            java.util.Map<Integer, byte[]> frames = new java.util.TreeMap<>();
            int nExp = -1;
            for (int i = 2; i < a.length; i++) {
                byte[] raw = Files.readAllBytes(Paths.get(a[i]));
                int p = 2; int[] v = new int[3]; int k = 0;
                while (k < 3) {
                    while (Character.isWhitespace(raw[p])) p++;
                    int st = p;
                    while (!Character.isWhitespace(raw[p])) p++;
                    v[k++] = Integer.parseInt(new String(raw, st, p - st));
                }
                p++;
                byte[] img = new byte[v[0] * v[1]];
                System.arraycopy(raw, p, img, 0, img.length);
                CamDecoder.Frame f = dec.decode(img, v[0], v[1]);
                System.out.println("  photo " + i + ": " + (f == null ? "FAIL" : ("idx=" + f.idx + " n=" + f.n)));
                if (f != null) { frames.put(f.idx, f.coded); nExp = f.n; }
            }
            if (nExp < 0 || frames.size() < nExp) { System.out.println("FAIL incomplete " + frames.size() + "/" + nExp); return; }
            FrameCodec.Manifest m = FrameCodec.assemble(frames);
            if (m == null) { System.out.println("FAIL assemble"); return; }
            boolean eq = java.util.Arrays.equals(orig, m.data);
            System.out.println("ASSEMBLE name=" + m.name + " len=" + m.data.length + " eq_original=" + eq);
            return;
        }
        byte[] img;
        int w, h;
        if (a[0].equals("pgm")) {
            byte[] raw = Files.readAllBytes(Paths.get(a[1]));
            int p = 2;
            int[] v = new int[3];
            int k = 0;
            while (k < 3) {
                while (Character.isWhitespace(raw[p])) p++;
                int st = p;
                while (!Character.isWhitespace(raw[p])) p++;
                v[k++] = Integer.parseInt(new String(raw, st, p - st));
            }
            p++;
            w = v[0];
            h = v[1];
            img = new byte[w * h];
            System.arraycopy(raw, p, img, 0, w * h);
        } else {
            w = Integer.parseInt(a[1]);
            h = Integer.parseInt(a[2]);
            img = Files.readAllBytes(Paths.get(a[3]));
        }
        String exp = null;
        String expPath = a.length >= (a[0].equals("pgm") ? 3 : 5) ? a[a.length - 1] : null;
        long t = System.currentTimeMillis();
        CamDecoder dec = new CamDecoder();
        CamDecoder.Frame f = dec.decode(img, w, h);
        long ms = System.currentTimeMillis() - t;
        if (f == null) {
            System.out.println("FAIL null " + ms + "ms");
            return;
        }
        boolean eq = true;
        if (expPath != null) {
            byte[] e = Files.readAllBytes(Paths.get(expPath));
            eq = java.util.Arrays.equals(e, f.coded);
        }
        System.out.println("OK idx=" + f.idx + " n=" + f.n + " len=" + f.coded.length + " eq=" + eq + " " + ms + "ms");
        if (a[0].equals("pgm") && a.length == 2) {
            Files.write(Paths.get(a[1] + ".coded"), f.coded);
        }
    }
}
