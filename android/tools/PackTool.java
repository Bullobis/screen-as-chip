package com.screenchip.app;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 桌面端校验工具（不进 APK）：直接调用 App 里的 FrameCodec.packPayload / unpackManifest（SC1/SC2 清单）。
 *   java com.screenchip.app.PackTool pack   <out_blob> <input_file> <name>
 *   java com.screenchip.app.PackTool unpack <in_blob>  <out_file>
 */
public class PackTool {
    public static void main(String[] a) throws Exception {
        if (a.length >= 4 && a[0].equals("pack")) {
            byte[] d = Files.readAllBytes(Paths.get(a[2]));
            FrameCodec.Packed pk = FrameCodec.packPayload(a[3], d);
            Files.write(Paths.get(a[1]), pk.payload);
            System.out.println("PACK method=" + pk.method + " raw=" + pk.rawBytes + " packed=" + pk.packedBytes + " blob=" + pk.payload.length);
        } else if (a.length >= 3 && a[0].equals("unpack")) {
            byte[] b = Files.readAllBytes(Paths.get(a[1]));
            FrameCodec.Manifest m = FrameCodec.unpackManifest(b);
            if (m == null) {
                System.out.println("UNPACK FAIL");
                return;
            }
            Files.write(Paths.get(a[2]), m.data);
            System.out.println("UNPACK ok name=" + m.name + " len=" + m.data.length);
        } else {
            System.out.println("usage: PackTool pack <out_blob> <input_file> <name> | unpack <in_blob> <out_file>");
        }
    }
}
