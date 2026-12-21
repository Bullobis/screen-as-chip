package com.screenchip.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 视频导入 / 导出（v1.2）—— 纯 Java + 系统自带 MediaCodec / MediaMuxer / MediaMetadataRetriever，无第三方依赖。
 *
 * 导出 exportMp4：
 *   按「视频自己的像素尺寸」重新建几何（cols = W/c − 32，rows = H/c − 32，几何全在帧头里），
 *   把每帧像素网格（白框 + 数据格）直接渲染进 H.264 编码器（COLOR_FormatYUV420Flexible），
 *   每个屏幕帧重复 repeat 次、帧率 fps，写成 MP4（H.264 / yuv420p / 每 1 秒一个关键帧）。
 *   视频尺寸向下取 16 的倍数，并自动查询编码器能力（不支持就按比例缩小，几何跟着重算）。
 *
 * 导入 importVideo：
 *   MediaMetadataRetriever 按固定步长（默认 100 ms）取帧 → 旋转元数据校正 → 转灰度 →
 *   指纹去重（H.264 有损，用粗量化采样指纹跳过“屏幕没换帧”的重复取样）→ CamDecoder.decode
 *   （与相机解码同一份：Otsu → PCA 亚像素四角 → 单应性拉正 → 盲同步 → 采样 → RS 纠错）→
 *   收齐 n 帧后 FrameCodec.assemble + SHA-256 校验 → 写到 Android/data/com.screenchip.app/files/Download/ScreenChip/。
 */
public final class VideoIo {
    private VideoIo() {
    }

    public interface Progress {
        void onProgress(String msg);
    }

    public static final class ExportResult {
        public File file;
        public int width, height, cell, cols, rows, frames, fps, repeat, bytes;
        public long mp4Bytes;
        public String codec;
        public Uri galleryUri;            // 已发布到系统相册（MediaStore）的 Uri；null = 没发布成功
        public String galleryName;        // 相册里的相对路径，如 "Movies/ScreenChip/xxx.mp4"
        public boolean galleryFailed;
    }

    public static final class ImportResult {
        public FrameCodec.Manifest manifest;
        public File saved;                     // 应用私有目录里的副本
        public Published published;            // 已写入公共目录/相册/下载 的结果
        public int videoFrames, samples, distinct, decodedFrames;
        public int nFrames = -1;
        public boolean ok;
        public String message = "";
    }

    // ============================================================ 公共：把还原出的文件保存到用户能看到的地方
    /** 发布结果：公共目录（相册/图片、相册/视频、音乐、下载）里的位置。 */
    public static final class Published {
        public Uri uri;                 // Android 10+ 为 content://MediaStore；7~9 为 file://；失败为 null
        public String relativePath;     // 如 "Pictures/ScreenChip/fig_pixels.png" / "Download/ScreenChip/a.bin"
        public String kind;             // 相册/图片 · 相册/视频 · 音乐 · 下载（文件管理 → Download/ScreenChip）
        public String mime = "application/octet-stream";
        public boolean ok = false;
    }

    public static String sanitizeName(String nm) {
        if (nm == null || nm.trim().isEmpty()) nm = "received.bin";
        nm = nm.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_");
        if (nm.trim().isEmpty() || nm.equals(".") || nm.equals("..")) nm = "received.bin";
        return nm;
    }

    /** 按扩展名猜 MIME：图片→相册图片、视频→相册视频、音频→音乐，其余→Download（文件管理可见）。 */
    public static String mimeOf(String name) {
        String e = name == null ? "" : name.toLowerCase(Locale.US);
        int i = e.lastIndexOf('.');
        e = i >= 0 ? e.substring(i + 1) : "";
        switch (e) {
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "heic": case "heif": return "image/heic";
            case "mp4": case "m4v": return "video/mp4";
            case "mov": return "video/quicktime";
            case "webm": return "video/webm";
            case "mkv": return "video/x-matroska";
            case "mp3": return "audio/mpeg";
            case "m4a": return "audio/mp4";
            case "wav": return "audio/wav";
            case "ogg": return "audio/ogg";
            case "flac": return "audio/flac";
            case "txt": case "log": case "md": case "csv": case "ini": return "text/plain";
            case "json": return "application/json";
            case "xml": return "application/xml";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "apk": return "application/vnd.android.package-archive";
            case "html": case "htm": return "text/html";
            default: return "application/octet-stream";
        }
    }

    /** Android 10+ 的 MediaStore 写入（单独一个类，避免旧系统加载时解析 API 29 的 MediaStore.Downloads）。 */
    private static final class Api29 {
        static Published publish(Context ctx, String clean, byte[] data, Published p) {
            boolean image = p.mime.startsWith("image/"), video = p.mime.startsWith("video/"), audio = p.mime.startsWith("audio/");
            Uri coll;
            String relDir, kind;
            if (image) {
                coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_PICTURES + "/ScreenChip";
                kind = "相册/图片";
            } else if (video) {
                coll = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_MOVIES + "/ScreenChip";
                kind = "相册/视频";
            } else if (audio) {
                coll = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_MUSIC + "/ScreenChip";
                kind = "音乐";
            } else {
                coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_DOWNLOADS + "/ScreenChip";
                kind = "下载（文件管理 → Download/ScreenChip）";
            }
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, clean);
                v.put(MediaStore.MediaColumns.MIME_TYPE, p.mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = ctx.getContentResolver().insert(coll, v);
                if (uri == null) return p;
                java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) {
                    ctx.getContentResolver().delete(uri, null, null);
                    return p;
                }
                os.write(data);
                os.flush();
                os.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, done, null, null);
                p.uri = uri;
                p.relativePath = relDir + "/" + clean;
                p.kind = kind;
                p.ok = true;
            } catch (Exception ignored) {
            }
            return p;
        }
    }

    /**
     * 把还原出的文件发布到用户可见的公共位置：
     *   · 图片 → 相册/Pictures/ScreenChip；视频 → 相册/Movies/ScreenChip；音频 → 音乐/Music/ScreenChip；
     *   · 其余（txt/json/bin/zip…）→ Download/ScreenChip（文件管理器「下载」里能看到）；
     *   · Android 10+ 走 MediaStore（不需要权限）；Android 7~9 写公共目录（需 WRITE_EXTERNAL_STORAGE）。
     * 失败时 ok=false（调用方退回应用私有目录里的副本并如实告知）。
     */
    public static Published publishFile(Context ctx, String name, byte[] data) {
        Published p = new Published();
        String clean = sanitizeName(name);
        p.mime = mimeOf(clean);
        if (Build.VERSION.SDK_INT >= 29) {
            return Api29.publish(ctx, clean, data, p);
        }
        String dir, kind;
        if (p.mime.startsWith("image/")) {
            dir = Environment.DIRECTORY_PICTURES;
            kind = "相册/图片";
        } else if (p.mime.startsWith("video/")) {
            dir = Environment.DIRECTORY_MOVIES;
            kind = "相册/视频";
        } else if (p.mime.startsWith("audio/")) {
            dir = Environment.DIRECTORY_MUSIC;
            kind = "音乐";
        } else {
            dir = Environment.DIRECTORY_DOWNLOADS;
            kind = "下载（文件管理 → Download/ScreenChip）";
        }
        try {
            File d = new File(Environment.getExternalStoragePublicDirectory(dir), "ScreenChip");
            if (!d.exists() && !d.mkdirs()) return p;
            File f = new File(d, clean);
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(data);
            fo.close();
            try {
                MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{p.mime}, null);
            } catch (Exception ignored) {
            }
            p.uri = Uri.fromFile(f);
            p.relativePath = dir + "/ScreenChip/" + clean;
            p.kind = kind;
            p.ok = true;
        } catch (Exception ignored) {
        }
        return p;
    }

    /** 调起系统分享/发送（把还原出的文件发给别的 App）。只对 content:// Uri 生效（file:// 会触发 FileUriExposedException）。 */
    public static boolean share(Context ctx, Uri uri, String mime) {
        if (uri == null || !"content".equals(uri.getScheme())) return false;
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(mime == null ? "*/*" : mime);
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(Intent.createChooser(i, "分享 / 发送还原出的文件").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ============================================================ 公共：保存还原出的文件
    /**
     * 把导出的 MP4 发布到系统「相册 / 视频」：
     *   · Android 10+（API 29+）：MediaStore.Video.Media 插入 Movies/ScreenChip/<名字>.mp4（IS_PENDING 写完后置 0），不需要任何权限，相册/文件管理器立即可见；
     *   · Android 7~9（API 24~28）：直接写到公共目录 /sdcard/Movies/ScreenChip/（需要 WRITE_EXTERNAL_STORAGE），再 MediaScanner 通知相册。
     * 返回相册 Uri；失败返回 null（调用方保留应用目录里的副本）。
     */
    private static Uri publishToGallery(Context ctx, File src, String displayName, ExportResult r) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenChip");
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return null;
                java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) {
                    ctx.getContentResolver().delete(uri, null, null);
                    return null;
                }
                FileInputStream in = new FileInputStream(src);
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                in.close();
                os.flush();
                os.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, done, null, null);
                return uri;
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ScreenChip");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File dst = new File(dir, displayName);
            FileInputStream in = new FileInputStream(src);
            FileOutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            try {
                MediaScannerConnection.scanFile(ctx, new String[]{dst.getAbsolutePath()}, new String[]{"video/mp4"}, null);
            } catch (Exception ignored) {
            }
            return Uri.fromFile(dst);
        } catch (Exception e) {
            return null;
        }
    }

    /** 把还原并校验过的文件写到 Android/data/com.screenchip.app/files/Download/ScreenChip/<原文件名>。 */
    public static File saveManifest(Context ctx, FrameCodec.Manifest m) {
        String nm = sanitizeName(m.name);
        File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ScreenChip");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, nm);
        try {
            FileOutputStream fo = new FileOutputStream(out);
            fo.write(m.data);
            fo.close();
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ============================================================ 导出：像素帧 → H.264 MP4
    private static int align16(int v) {
        return v & ~15;
    }

    /** 找一个支持 w×h（H.264）的视频编码器；没有返回 null。 */
    private static MediaCodecInfo findAvcEncoder(int w, int h) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                try {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    if (caps == null) continue;
                    MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
                    if (vc == null) continue;
                    if (!vc.isSizeSupported(w, h)) continue;
                    // 至少要有 YUV420 系列的一种颜色格式
                    boolean yuv = false;
                    for (int cf : caps.colorFormats) {
                        if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                                || cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                                || cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                            yuv = true;
                            break;
                        }
                    }
                    if (!yuv) continue;
                    return info;
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static int pickColorFormat(MediaCodecInfo.CodecCapabilities caps) {
        for (int cf : caps.colorFormats) {
            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) return cf;
        }
        for (int cf : caps.colorFormats) {
            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) return cf;
        }
        for (int cf : caps.colorFormats) {
            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) return cf;
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
    }

    /** ARGB → 灰度（Y 分量，和 MediaCodec 的 Y 平面一致）。 */
    private static void argbToGray(int[] px, byte[] gray) {
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            gray[i] = (byte) ((((c >> 16) & 0xff) * 77 + ((c >> 8) & 0xff) * 150 + (c & 0xff) * 29) >> 8);
        }
    }

    /** 把灰度图写进 MediaCodec 的输入 Image（YUV420 flexible：逐平面按 rowStride / pixelStride 写，色度填 128）。 */
    private static void fillImage(Image img, byte[] gray, int w, int h) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yb = planes[0].getBuffer();
        int yRow = planes[0].getRowStride(), yPix = planes[0].getPixelStride();
        if (yPix == 1) {
            for (int r = 0; r < h; r++) {
                yb.position(r * yRow);
                yb.put(gray, r * w, w);
            }
        } else {
            for (int r = 0; r < h; r++) {
                for (int c = 0; c < w; c++) {
                    yb.position(r * yRow + c * yPix);
                    yb.put(gray[r * w + c]);
                }
            }
        }
        int cw = w / 2, ch = h / 2;
        for (int pi = 1; pi <= 2 && pi < planes.length; pi++) {
            ByteBuffer pb = planes[pi].getBuffer();
            int row = planes[pi].getRowStride(), pix = planes[pi].getPixelStride();
            for (int r = 0; r < ch; r++) {
                if (pix == 1) {
                    pb.position(r * row);
                    for (int c = 0; c < cw; c++) pb.put((byte) 128);
                } else {
                    for (int c = 0; c < cw; c++) {
                        pb.position(r * row + c * pix);
                        pb.put((byte) 128);
                    }
                }
            }
        }
    }

    /** 输出缓冲 → 封装进 MP4；返回是否遇到 EOS。 */
    private static final class MuxState {
        MediaMuxer muxer;
        boolean started = false;
        int track = -1;
        boolean eos = false;
        int outCount = 0;
    }

    private static void drain(MediaCodec codec, MuxState ms) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (true) {
            int oi = codec.dequeueOutputBuffer(bi, 0);
            if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!ms.started) {
                    ms.track = ms.muxer.addTrack(codec.getOutputFormat());
                    ms.muxer.start();
                    ms.started = true;
                }
                continue;
            }
            if (oi < 0) continue;                       // INFO_OUTPUT_BUFFERS_CHANGED 等：忽略
            ByteBuffer ob = codec.getOutputBuffer(oi);
            if (ob != null && ms.started && bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                ob.position(bi.offset);
                ob.limit(bi.offset + bi.size);
                ms.muxer.writeSampleData(ms.track, ob, bi);
                ms.outCount++;
            }
            boolean e = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            codec.releaseOutputBuffer(oi, false);
            if (e) {
                ms.eos = true;
                break;
            }
        }
    }

    /**
     * 把待发送文件编码成 MP4 视频（H.264）。视频尺寸自动取屏幕尺寸向下对齐 16 并查询编码器能力，
     * 几何（cols/rows/cell）按视频尺寸重算并写进帧头，所以不需要任何缩放插值。
     */
    public static ExportResult exportMp4(Context ctx, String name, byte[] data, int wantW, int wantH,
                                         int cellWanted, int fps, int repeat, Progress cb) throws Exception {
        // 1) 选视频尺寸（16 的倍数）+ 编码器 + 几何 + 分帧
        double[] scales = {1.0, 0.95, 0.9, 0.85, 0.8, 0.75, 0.7, 0.65, 0.6, 0.5, 0.4};
        MediaCodecInfo info = null;
        FrameCodec.Geom g = null;
        FrameCodec.Encoded enc = null;
        int vw = 0, vh = 0;
        String lastErr = null;
        for (double s : scales) {
            int cw = align16((int) Math.round(wantW * s)), ch = align16((int) Math.round(wantH * s));
            if (cw < 256 || ch < 160) break;
            MediaCodecInfo inf = findAvcEncoder(cw, ch);
            if (inf == null) continue;
            FrameCodec.Geom gg;
            try {
                // 自动压缩（DEFLATE）+ 自动降格：该视频尺寸下从 cellWanted 往下试到 1 px
                enc = FrameCodec.encodeAuto(name, data, cw, ch, cellWanted);
                gg = enc.geom;
            } catch (Exception e) {
                lastErr = e.getMessage();
                break;                                   // 容量不够：再缩小视频只会更小，直接报错
            }
            info = inf;
            g = gg;
            vw = cw;
            vh = ch;
            break;
        }
        if (info == null || enc == null) {
            throw new IllegalStateException(lastErr != null ? lastErr : "这台手机的 H.264 编码器不支持所需尺寸，无法导出视频");
        }

        File dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ScreenChip");
        if (!dir.exists()) dir.mkdirs();
        String base = name == null ? "video" : name.replaceAll("\\.[A-Za-z0-9]{1,8}$", "");
        base = base.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_");
        if (base.trim().isEmpty()) base = "video";
        File out = new File(dir, base + ".mp4");
        File tmp = new File(dir, base + ".mp4.part");
        if (tmp.exists()) tmp.delete();

        int n = enc.coded.size();
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        boolean muxStarted = false;
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            int colorFmt = pickColorFormat(caps);
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, vw, vh);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFmt);
            // 黑白像素网格是高频信号：码率给足（约 6 bit/像素/秒），每 1 秒一个关键帧，任意位置取帧都清晰
            int bitrate = Math.max(4_000_000, Math.min(120_000_000, vw * vh * fps / 2));
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec = MediaCodec.createByCodecName(info.getName());
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();

            muxer = new MediaMuxer(tmp.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MuxState ms = new MuxState();
            ms.muxer = muxer;

            int[] px = new int[vw * vh];
            byte[] gray = new byte[vw * vh];
            final int ySize = vw * vh, bufSize = vw * vh * 3 / 2;
            long frameDurUs = 1_000_000L / Math.max(1, fps);
            int guardLimit = 500;
            for (int idx = 0; idx < n; idx++) {
                FrameCodec.renderFrame(enc.coded.get(idx), idx, n, g, px);
                argbToGray(px, gray);
                for (int rep = 0; rep < repeat; rep++) {
                    long ptsUs = (long) (idx * repeat + rep) * frameDurUs;
                    boolean submitted = false;
                    int guard = 0;
                    while (!submitted && guard++ < guardLimit) {
                        int inIdx = codec.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = codec.getInputBuffer(inIdx);
                            if (ib == null) continue;
                            boolean filled = false;
                            try {
                                Image img = codec.getInputImage(inIdx);     // YUV420 flexible：走 Image 平面（自动适配 rowStride/pixelStride）
                                if (img != null) {
                                    fillImage(img, gray, vw, vh);
                                    filled = true;
                                }
                            } catch (Exception ignored) {
                            }
                            int qsize;
                            if (filled) {
                                qsize = ib.capacity();                      // Image 写入后整块交给编码器
                            } else {
                                ib.clear();                                 // 退回紧凑 YUV420 字节布局：Y + 全 128 色度
                                ib.put(gray, 0, ySize);
                                for (int k = ySize; k < bufSize; k++) ib.put((byte) 128);
                                qsize = bufSize;
                            }
                            codec.queueInputBuffer(inIdx, 0, qsize, ptsUs, 0);
                            submitted = true;
                        }
                        drain(codec, ms);
                    }
                    if (!submitted) throw new IllegalStateException("编码器无响应（输入缓冲一直不可用）");
                }
                if (cb != null) cb.onProgress("正在编码视频帧 " + (idx + 1) + " / " + n + " …");
            }
            // 送 EOS 并把剩余输出排空
            boolean eosSent = false;
            int guard = 0;
            while (!ms.eos && guard++ < 5000) {
                if (!eosSent) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, (long) n * repeat * frameDurUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosSent = true;
                    }
                }
                drain(codec, ms);
            }
            muxStarted = ms.started;
        } finally {
            try {
                if (codec != null) codec.stop();
            } catch (Exception ignored) {
            }
            try {
                if (codec != null) codec.release();
            } catch (Exception ignored) {
            }
            try {
                if (muxer != null) muxer.stop();          // 把 MP4 的 moov 写完（未 start 会抛异常，忽略）
            } catch (Exception ignored) {
            }
            try {
                if (muxer != null) muxer.release();
            } catch (Exception ignored) {
            }
        }
        if (!muxStarted || !tmp.exists() || tmp.length() == 0) {
            if (tmp.exists()) tmp.delete();
            throw new IllegalStateException("视频写入失败（编码器没有输出有效帧）");
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            tmp.delete();
            throw new IllegalStateException("无法写入视频文件");
        }
        ExportResult r = new ExportResult();
        r.file = out;
        r.width = vw;
        r.height = vh;
        r.cell = g.cell;
        r.cols = g.cols;
        r.rows = g.rows;
        r.frames = n;
        r.fps = fps;
        r.repeat = repeat;
        r.mp4Bytes = out.length();
        r.codec = info.getName();
        // 发布到系统相册（Android 10+ 走 MediaStore，无需权限；失败不影响应用目录里的副本）
        Uri gu = publishToGallery(ctx, out, out.getName(), r);
        if (gu != null) {
            r.galleryUri = gu;
            r.galleryName = Environment.DIRECTORY_MOVIES + "/ScreenChip/" + out.getName();
        } else {
            r.galleryFailed = true;
        }
        return r;
    }

    // ============================================================ 导入：视频文件 → 解析还原
    private static long fingerprint(byte[] gray) {
        long h = 1125899906842597L;
        for (int i = 0; i < gray.length; i += 17) h = 31 * h + (gray[i] >> 5);   // 粗量化，抗 H.264 轻微噪声
        return h;
    }

    private static Bitmap rotateBitmap(Bitmap b, int deg) {
        Matrix m = new Matrix();
        m.postRotate(deg);
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, false);
    }

    /**
     * 从一个视频文件（本地 Uri）里解析出屏幕帧并还原文件。
     * stepMs：标准取样步长（默认 100 ms）。v1.7 起采用「粗扫 → 标准 → 细扫」三段：
     *   先按 max(stepMs,200) ms 粗扫（自己导出的视频每帧停留 ≥200 ms，粗扫必中），收齐即结束，取样次数约省一半；
     *   没收齐再按 stepMs 重扫；仍缺帧再按 50 ms 细扫一次（只对疑似持帧很短的拍屏视频有用）。
     * 每一帧解不出时记录 CamDecoder.why，最终如实写进结果消息（v1.7 诊断）。
     */
    public static ImportResult importVideo(Context ctx, Uri uri, int stepMs, Progress cb) {
        ImportResult res = new ImportResult();
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(ctx, uri);
            long durMs = 0;
            int rot = 0;
            try {
                String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durMs = Long.parseLong(d);
            } catch (Exception ignored) {
            }
            try {
                String rt = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (rt != null) rot = Integer.parseInt(rt);
            } catch (Exception ignored) {
            }
            if (durMs <= 0) durMs = 60_000;                       // 拿不到时长：最多试 60 s
            durMs = Math.min(durMs, 10 * 60_000L);                // 上限 10 分钟
            if (stepMs < 40) stepMs = 40;
            CamDecoder dec = new CamDecoder();
            TreeMap<Integer, byte[]> frames = new TreeMap<>();
            int nFrames = -1;
            String lastWhy = "";
            final int[] passes = {Math.max(stepMs, 200), stepMs, 50};
            boolean complete = false;
            for (int pi = 0; pi < passes.length && !complete; pi++) {
                int step = passes[pi];
                if (pi == 2 && !(nFrames > 0 && frames.size() < nFrames)) break;   // 只有“已识别但缺帧”才值得 50 ms 细扫
                final int passNo = pi + 1;
                long lastFp = 0;
                boolean hasLast = false;
                for (long t = 0; t <= durMs && !complete; t += step) {
                    Bitmap bmp = null, cur = null;
                    try {
                        bmp = r.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                    } catch (Exception ignored) {
                    }
                    if (bmp == null) continue;
                    res.samples++;
                    try {
                        cur = bmp;
                        if (rot == 90 || rot == 180 || rot == 270) {
                            cur = rotateBitmap(bmp, rot);              // 视频带旋转元数据：转回屏幕本来的方向再解码
                        }
                        int bw = cur.getWidth(), bh = cur.getHeight();
                        int[] pix = new int[bw * bh];
                        cur.getPixels(pix, 0, bw, 0, 0, bw, bh);
                        byte[] gray = new byte[bw * bh];
                        for (int i = 0; i < pix.length; i++) {
                            int c = pix[i];
                            gray[i] = (byte) ((((c >> 16) & 0xff) * 77 + ((c >> 8) & 0xff) * 150 + (c & 255) * 29) >> 8);
                        }
                        long fp = fingerprint(gray);
                        if (!hasLast || fp != lastFp) {
                            hasLast = true;
                            lastFp = fp;
                            res.distinct++;
                            CamDecoder.Frame f = null;
                            try {
                                f = dec.decode(gray, bw, bh);
                            } catch (Exception ignored) {
                            }
                            if (f != null) {
                                res.decodedFrames++;
                                if (!frames.containsKey(f.idx)) frames.put(f.idx, f.coded);
                                nFrames = f.n;
                                complete = frames.size() >= nFrames;
                            } else if (dec.why != null && dec.why.length() > 0) {
                                lastWhy = dec.why;
                            }
                        }
                    } finally {
                        if (cur != null && cur != bmp) cur.recycle();
                        bmp.recycle();
                    }
                    if (cb != null) {
                        cb.onProgress("解析视频（第 " + passNo + " 遍，步长 " + step + " ms）"
                                + String.format(Locale.US, " %.1f", t / 1000.0) + " / "
                                + String.format(Locale.US, "%.1f", durMs / 1000.0) + " s · 已取 " + res.samples + " 帧 "
                                + (nFrames > 0 ? "· 已解出 " + frames.size() + "/" + nFrames + " 帧" : "· 尚未识别到屏幕帧"));
                    }
                }
                if (!complete && nFrames < 0 && pi >= 1) break;        // 标准步长仍一帧都没识别到：不再做 50 ms 细扫
            }
            res.videoFrames = res.samples;
            res.nFrames = nFrames;
            if (nFrames > 0 && frames.size() >= nFrames) {
                FrameCodec.Manifest m = FrameCodec.assemble(new TreeMap<>(frames));
                if (m != null) {
                    res.manifest = m;
                    res.saved = saveManifest(ctx, m);                       // 应用私有目录留一份副本
                    res.published = publishFile(ctx, m.name, m.data);      // 同时放进相册/下载（用户可见）
                    res.ok = true;
                    String head = "✓ 视频解析完成：共 " + nFrames + " 帧 → " + m.name + "（" + m.data.length + " 字节），SHA-256 校验通过";
                    if (res.published.ok) {
                        res.message = head + "\n→ 已保存到 " + res.published.kind + "：" + res.published.relativePath
                                + "\n（点下方“分享 / 发送”可直接发给别的 App）";
                    } else {
                        res.message = head + "\n⚠ 未能写入公共目录（相册/下载），只留在应用目录："
                                + (res.saved != null ? res.saved.getAbsolutePath() : "写文件失败")
                                + (Build.VERSION.SDK_INT < 29 ? "\n（Android 7~9 需要存储权限才能写入公共目录）" : "");
                    }
                } else {
                    res.message = "收齐了 " + nFrames + " 帧，但 RS 纠错后拼装/SHA-256 校验失败（视频压缩过狠或丢帧）。\n"
                            + diagLine(lastWhy, res)
                            + "\n建议：换 4~8 px 格重新导出（每帧停留≥300 ms、码率更足），或把原视频直接发给对方而不是经微信等二次压缩。";
                }
            } else if (nFrames > 0) {
                res.message = "视频里只解析出 " + frames.size() + " / " + nFrames + " 帧（缺帧）。\n"
                        + diagLine(lastWhy, res)
                        + "\n建议：导出时每帧多停留几次（≥300 ms），视频别被截断；或改用 4 px 格重新导出。";
            } else {
                res.message = "这段视频里没有识别到屏幕帧。\n"
                        + diagLine(lastWhy, res)
                        + "\nApp 导出的 MP4、对全屏播放的录屏、相机拍的屏幕视频都可以导入解析；请确保白框四边完整入画、画面清晰、顺序横屏（不要套滤镜/转码）。";
            }
        } catch (Exception e) {
            res.message = "读取视频失败：" + e;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    private static String diagLine(String why, ImportResult res) {
        if (why == null || why.length() == 0) {
            return "· 诊断：取样到的画面都没能通过解码（未拿到具体失败原因）。";
        }
        return "· 诊断：最后一次未解出的原因 → " + why + "（本次共取样 " + res.samples + " 帧，去重后解码 " + res.distinct + " 次）";
    }

    /** 从图片（相册选一张屏幕照片/截图）解析屏幕帧；仅当该文件只有 1 帧时可直接还原。 */
    public static ImportResult importImage(Context ctx, Uri uri, Progress cb) {
        ImportResult res = new ImportResult();
        Bitmap bmp = null, cur = null;
        try {
            int rot = 0;
            try {
                InputStream in0 = ctx.getContentResolver().openInputStream(uri);
                if (in0 != null) {
                    ExifInterface ex = new ExifInterface(in0);
                    int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                    if (o == ExifInterface.ORIENTATION_ROTATE_90) rot = 90;
                    else if (o == ExifInterface.ORIENTATION_ROTATE_180) rot = 180;
                    else if (o == ExifInterface.ORIENTATION_ROTATE_270) rot = 270;
                    in0.close();
                }
            } catch (Exception ignored) {
            }
            try {
                InputStream in = ctx.getContentResolver().openInputStream(uri);
                if (in == null) {
                    res.message = "打不开这张图片。";
                    return res;
                }
                bmp = BitmapFactory.decodeStream(in);
                in.close();
            } catch (OutOfMemoryError oom) {
                res.message = "图片太大，内存不足，无法解析（请用未裁剪的原图或直接导出视频再解析）。";
                return res;
            }
            if (bmp == null) {
                res.message = "不是可识别的图片格式（HEIF 等旧系统不支持的格式请先转成 PNG/JPEG）。";
                return res;
            }
            res.samples = 1;
            res.distinct = 1;
            cur = bmp;
            if (rot == 90 || rot == 180 || rot == 270) cur = rotateBitmap(bmp, rot);
            int bw = cur.getWidth(), bh = cur.getHeight();
            int[] pix = new int[bw * bh];
            cur.getPixels(pix, 0, bw, 0, 0, bw, bh);
            byte[] gray = new byte[bw * bh];
            for (int i = 0; i < pix.length; i++) {
                int c = pix[i];
                gray[i] = (byte) ((((c >> 16) & 0xff) * 77 + ((c >> 8) & 0xff) * 150 + (c & 255) * 29) >> 8);
            }
            if (cb != null) cb.onProgress("图片 " + bw + "×" + bh + " px，正在定位白框并解码…");
            CamDecoder dec = new CamDecoder();
            CamDecoder.Frame f = dec.decode(gray, bw, bh);
            if (f != null) {
                res.decodedFrames = 1;
                res.nFrames = f.n;
                if (f.n == 1) {
                    TreeMap<Integer, byte[]> fr = new TreeMap<>();
                    fr.put(f.idx, f.coded);
                    FrameCodec.Manifest m = FrameCodec.assemble(fr);
                    if (m != null) {
                        res.manifest = m;
                        res.saved = saveManifest(ctx, m);
                        res.published = publishFile(ctx, m.name, m.data);
                        res.ok = true;
                        String head = "✓ 图片解析完成：1 帧 → " + m.name + "（" + m.data.length + " 字节），SHA-256 校验通过";
                        if (res.published.ok) {
                            res.message = head + "\n→ 已保存到 " + res.published.kind + "：" + res.published.relativePath
                                    + "\n（点下方“分享 / 发送”可直接发给别的 App）";
                        } else {
                            res.message = head + "\n⚠ 未能写入公共目录（相册/下载），只留在应用目录："
                                    + (res.saved != null ? res.saved.getAbsolutePath() : "写文件失败");
                        }
                    } else {
                        res.message = "解出 1 帧，但清单拼装/SHA-256 校验失败（RS 纠错后仍不一致）。";
                    }
                } else {
                    res.message = "这张图是整份文件的第 " + (f.idx + 1) + " / " + f.n + " 帧（CRC 已通过），单张图还原不出完整文件。\n"
                            + "请用「从视频文件解析」导入包含全部 " + f.n + " 帧的视频；或继续把其余帧的图片一起提供（当前仅支持视频多帧拼装）。";
                }
            } else {
                res.message = "这张图片里没有识别出屏幕帧。\n· 诊断：" + dec.why
                        + "\n建议：选 App 全屏播放时的无损截图，或相机正对屏幕拍的照片（白框四边完整、对焦清晰、不要裁掉边框）。";
            }
        } catch (Exception e) {
            res.message = "解析图片失败：" + e;
        } finally {
            try {
                if (cur != null && cur != bmp) cur.recycle();
                if (bmp != null) bmp.recycle();
            } catch (Exception ignored) {
            }
        }
        return res;
    }
}
