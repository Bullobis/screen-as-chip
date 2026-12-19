package com.screenchip.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.Locale;

/**
 * 桌面端校验工具（不进 APK）：直接调用 App 里的 RS / FrameCodec 类，把结果写出来给 Python 端逐字节比对。
 *   java com.screenchip.app.EncodeTool rstest
 *   java com.screenchip.app.EncodeTool encode <name> <file> <outdir> <W> <H> <cell>
 */
public class EncodeTool {
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        if (args.length > 0 && args[0].equals("rstest")) {
            BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
            Writer w = new OutputStreamWriter(System.out);
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                byte[] blk = new byte[RS.K];
                for (int i = 0; i < RS.K; i++) blk[i] = (byte) Integer.parseInt(line.substring(2 * i, 2 * i + 2), 16);
                byte[] cw = RS.encodeBlock(blk, 0);
                StringBuilder sb = new StringBuilder();
                for (byte b : cw) sb.append(String.format("%02x", b & 0xff));
                w.write(sb.append('\n').toString());
            }
            w.flush();
        } else if (args.length >= 7 && args[0].equals("encode")) {
            String name = args[1];
            byte[] data = readAll(new FileInputStream(args[2]));
            File out = new File(args[3]);
            out.mkdirs();
            int W = Integer.parseInt(args[4]), H = Integer.parseInt(args[5]), cell = Integer.parseInt(args[6]);
            FrameCodec.Geom g = new FrameCodec.Geom(W, H, cell);
            FrameCodec.Encoded enc = FrameCodec.encode(name, data, g);
            try (Writer w = new OutputStreamWriter(new FileOutputStream(new File(out, "info.txt")), "UTF-8")) {
                w.write("name=" + enc.name + "\ndataBytes=" + enc.dataBytes + "\npayloadBytes=" + enc.payloadBytes
                        + "\nnFrames=" + enc.coded.size() + "\nW=" + W + "\nH=" + H + "\ncell=" + cell
                        + "\ncols=" + g.cols + "\nrows=" + g.rows + "\nkData=" + g.kData + "\n");
            }
            int[] px = new int[W * H];
            byte[] gray = new byte[W * H];
            for (int i = 0; i < enc.coded.size(); i++) {
                byte[] coded = enc.coded.get(i);
                try (FileOutputStream fo = new FileOutputStream(new File(out, "coded_" + i + ".bin"))) {
                    fo.write(coded);
                }
                FrameCodec.renderFrame(coded, i, enc.coded.size(), g, px);
                for (int k = 0; k < px.length; k++) gray[k] = (byte) (px[k] & 0xff);
                try (FileOutputStream fo = new FileOutputStream(new File(out, "frame_" + i + ".pgm"))) {
                    fo.write(("P5\n" + W + " " + H + "\n255\n").getBytes("US-ASCII"));
                    fo.write(gray);
                }
            }
            System.out.println("frames=" + enc.coded.size() + " payload=" + enc.payloadBytes + " data=" + enc.dataBytes
                    + " cols=" + g.cols + " rows=" + g.rows + " kData=" + g.kData);
        } else {
            System.err.println("usage: rstest | encode <name> <file> <outdir> <W> <H> <cell>");
            System.exit(2);
        }
    }

    static byte[] readAll(FileInputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }
}