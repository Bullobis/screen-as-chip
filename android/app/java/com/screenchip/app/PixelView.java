package com.screenchip.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/**
 * 全屏显示屏幕帧位图。位图尺寸 = 当前窗口的**原生像素尺寸**（例如 2400×1080），
 * 一个数据格恰好占 cell×cell 个设备像素，1:1 绘制、最近邻、不缩放（不留重采样模糊）。
 */
public class PixelView extends View {
    private Bitmap bmp;
    private int[] px;
    private FrameCodec.Geom geom;
    private final Paint paint = new Paint();
    private final Rect dst = new Rect();

    public PixelView(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        paint.setFilterBitmap(false);
        paint.setAntiAlias(false);
        paint.setDither(false);
    }

    /** 按几何参数（重新）分配位图。尺寸没变时只更新引用。 */
    public void setGeom(FrameCodec.Geom g) {
        if (bmp != null && geom != null && geom.canvasW == g.canvasW && geom.canvasH == g.canvasH) {
            geom = g;
            return;
        }
        geom = g;
        bmp = Bitmap.createBitmap(g.canvasW, g.canvasH, Bitmap.Config.ARGB_8888);
        px = new int[g.canvasW * g.canvasH];
    }

    /** 更新为第 idx 帧（coded 为 RS 码字）。 */
    public void show(byte[] coded, int idx, int nFrames) {
        if (geom == null || bmp == null) return;
        FrameCodec.renderFrame(coded, idx, nFrames, geom, px);
        bmp.setPixels(px, 0, geom.canvasW, 0, 0, geom.canvasW, geom.canvasH);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (geom == null || bmp == null) return;
        int vw = getWidth(), vh = getHeight();
        if (vw == 0 || vh == 0) return;
        // 位图与视图同尺寸时正好 1:1；若系统给了更小的区域则最近邻缩小（不插值）
        if (vw == geom.canvasW && vh == geom.canvasH) {
            c.drawBitmap(bmp, 0, 0, paint);
            return;
        }
        float s = Math.min(vw / (float) geom.canvasW, vh / (float) geom.canvasH);
        int dw = Math.round(geom.canvasW * s), dh = Math.round(geom.canvasH * s);
        int l = (vw - dw) / 2, t = (vh - dh) / 2;
        dst.set(l, t, l + dw, t + dh);
        c.drawBitmap(bmp, null, dst, paint);
    }
}