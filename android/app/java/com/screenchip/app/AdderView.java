package com.screenchip.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 屏幕元胞自动机加法器的“像素面板”：
 * 每个格子是一个 1 bit 元胞，列 = 一个二进制位，行 = a / b / 进位 / 和 / 完成。
 * 一个节拍（tick）只推进一列：进位波从最低位（最右列）向高位爬一格。
 */
public class AdderView extends View {
    private static final String[] ROW_NAMES = {"A", "B", "进位", "和", "完成"};
    private static final int[] COLORS = {0xFF5B9DFF, 0xFF39D98A, 0xFFFFB020, 0xFFF5F5FA, 0xFF7FD4FF};

    private int bits = 16;
    private long a, b, result;
    private int[] sa, sb, sc, ss, sd;   // 下标 i = 第 i 个节拍已处理的列（LSB 起）
    private int tick = 0;               // 已完成的节拍数（= 已定稿的列数）
    private boolean done = false;

    private final Paint pCell = new Paint();
    private final Paint pLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pNote = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pCur = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDigit = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    public AdderView(Context c) {
        super(c);
        pLabel.setColor(0xFF9A9AA8);
        pNote.setColor(0xFF9A9AA8);
        pCur.setStyle(Paint.Style.STROKE);
        pCur.setColor(0xFFFFB020);
        pDigit.setColor(0xE60F1116);
        pDigit.setTextAlign(Paint.Align.CENTER);
        setBackgroundColor(0xFF0F1116);
    }

    /** 载入两个操作数并复位（结果清零，等待第一个节拍）。 */
    public void load(long a, long b, int bits) {
        this.bits = bits;
        this.a = a;
        this.b = b;
        this.result = 0;
        this.sa = new int[bits + 1];
        this.sb = new int[bits + 1];
        this.sc = new int[bits + 1];
        this.ss = new int[bits + 1];
        this.sd = new int[bits + 1];
        for (int i = 0; i < bits; i++) {
            sa[i] = (int) ((a >>> i) & 1);
            sb[i] = (int) ((b >>> i) & 1);
        }
        this.tick = 0;
        this.done = false;
        invalidate();
    }

    /** 推进一个节拍：处理第 tick 位（从 LSB 数）。输入只来自像素网格里的元胞状态。 */
    public boolean tick() {
        if (done || tick >= bits) return true;
        int i = tick;
        int cin = sc[i];                                  // 从上一列元胞读进位
        int s = sa[i] ^ sb[i] ^ cin;                      // 和
        int cout = (sa[i] & sb[i]) | (sa[i] & cin) | (sb[i] & cin); // 进位
        ss[i] = s;
        sc[i + 1] = cout;
        sd[i] = 1;                                        // 完成位
        if (s == 1) result |= (1L << i);
        tick++;
        done = (tick == bits);
        invalidate();
        return done;
    }

    /** 已完成的节拍数（= 已定稿的列数）。 */
    public int getTick() {
        return tick;
    }

    public int getBits() {
        return bits;
    }

    public long getResult() {
        return result;
    }

    public boolean isDone() {
        return done;
    }

    public long getA() {
        return a;
    }

    public long getB() {
        return b;
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0 || sa == null) return;
        float labelW = dp(44);
        float gap = dp(4);
        float noteH = dp(26);
        int rows = 5;
        float cellW = (w - labelW - dp(6)) / bits;
        float cellH = Math.min((h - noteH - dp(8)) / rows - gap, dp(40));
        float top = dp(6);

        pNote.setTextSize(dp(11));
        pLabel.setTextSize(Math.min(dp(12), cellH * 0.55f));
        for (int row = 0; row < rows; row++) {
            float y = top + row * (cellH + gap);
            c.drawText(ROW_NAMES[row], dp(2), y + cellH * 0.68f, pLabel);
        }
        for (int i = 0; i < bits; i++) {
            int col = bits - 1 - i;                       // MSB 在左
            float x = labelW + dp(3) + col * cellW;
            drawRow(c, x, top, cellW, cellH, gap, 0, sa[i]);
            drawRow(c, x, top, cellW, cellH, gap, 1, sb[i]);
            drawRow(c, x, top, cellW, cellH, gap, 2, sc[i]);
            drawRow(c, x, top, cellW, cellH, gap, 3, ss[i]);
            drawRow(c, x, top, cellW, cellH, gap, 4, sd[i]);
            if (!done && i == tick) {                     // 当前正在处理的列
                float y0 = top, y1 = top + 5 * (cellH + gap) - gap;
                r.set(x - dp(1.5f), y0 - dp(1.5f), x + cellW + dp(1.5f), y1 + dp(1.5f));
                pCur.setStrokeWidth(dp(2));
                c.drawRoundRect(r, dp(4), dp(4), pCur);
            }
        }
        // 底部说明：各行的颜色图例 + 当前节拍
        String note = done ? "完成：" + bits + " 个节拍，所有列已定稿"
                : "节拍 " + tick + " / " + bits + "　·　进位波从右（最低位）向左（最高位）爬";
        float ny = top + 5 * (cellH + gap) + dp(16);
        c.drawText(note, dp(2), ny, pNote);
    }

    private void drawRow(Canvas c, float x, float top, float cw, float ch, float gap, int row, int v) {
        float y = top + row * (ch + gap);
        float pad = Math.max(dp(1), cw * 0.06f);
        r.set(x + pad, y, x + cw - pad, y + ch);
        if (row == 3) {
            pCell.setColor(v == 1 ? COLORS[3] : 0xFF20242D);     // 和：亮白
        } else if (row == 4) {
            pCell.setColor(v == 1 ? COLORS[4] : 0xFF181B22);     // 完成位：浅蓝
        } else {
            pCell.setColor(v == 1 ? COLORS[row] : 0xFF1A1E26);
        }
        c.drawRoundRect(r, dp(3), dp(3), pCell);
        if (v == 1 && row < 4) {                               // 亮格里写个深色的 1，方便离远看
            pDigit.setTextSize(ch * 0.56f);
            float tx = (r.left + r.right) / 2, ty = r.top + ch * 0.70f;
            c.drawText("1", tx, ty, pDigit);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}