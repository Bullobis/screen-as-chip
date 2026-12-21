package com.screenchip.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * 屏幕芯片 ScreenChip —— 把手机屏幕当成一块“原生像素”的并行存储 / 运算面板。
 *   · 文件：选一个小文件 -> 按本机屏幕真实像素分辨率生成白框像素网格 -> 全屏循环播放（给另一台手机拍）
 *   · 文字：输入一段文字，同样编码成全屏帧播放
 *   · 计算：屏幕元胞自动机加法器，一帧 = 一个节拍，进位每拍爬一格
 * 屏幕像素由系统 WindowMetrics 实时读出；横竖屏、挖孔、不同分辨率都自动适配。
 */
public class MainActivity extends Activity {
    // 配色
    static final int C_BG = 0xFF0F1116, C_FG = 0xFFE8E8EE, C_SUB = 0xFF9A9AA8, C_ACC = 0xFF5B9DFF;
    static final int C_OK = 0xFF39D98A, C_WARN = 0xFFFFB020, C_PANEL = 0xFF1A1F28, C_CHIP_OFF = 0xFF1E2430;

    static final int[] CELLS = {1, 2, 4, 6, 8, 12};
    static final int[] HOLDS = {250, 450, 800};
    static final int[] BITS = {8, 16, 24};
    static final int REQ_PICK = 1001, REQ_PICK_VIDEO = 1002, REQ_WRITE_PERM = 1003, REQ_PICK_IMAGE = 1004;
    static final int[] REPS = {2, 3};
    static final String PREF = "screenchip";

    final Handler ui = new Handler(Looper.getMainLooper());

    FrameLayout root, panelHost, playOverlay;
    LinearLayout mainBox, tabRow, cellRow, holdRow, bitRow, repRow;
    View[] panels = new View[5];
    TextView[] tabs = new TextView[5];
    TextView screenInfo, fileInfo, playBadge, computeStatus, textInfo;
    PixelView pixelView;
    AdderView adderView;
    EditText etText, etA, etB;
    int mode = 0;

    // 设备屏幕信息
    int fullW = 1080, fullH = 1920, dpi = 400;
    float refreshHz = 60f;

    // 待发送内容与设置
    String pendingName = null;
    byte[] pendingData = null;
    int cellPref = 1, holdMs = 450, computeBits = 16;   // 默认 1 px/格：每个屏幕像素都是 1 bit（全像素）
    int repeatPref = 3;                                 // v1.7：导出 MP4 每帧重复次数（2 次=200ms，3 次=300ms）

    // 播放状态
    boolean playing = false;
    int playIdx = 0;
    FrameCodec.Encoded playEnc;

    // 计算状态
    boolean autoLoop = false;
    long compA = 0, compB = 0;

    // 视频导出 / 导入（v1.2）
    boolean videoBusy = false, writePermAsked = false;
    TextView recvStatus;
    Button exportBtn, recvShareBtn, textExportBtn, textSaveBtn, textShareBtn;
    Button exportShareBtn, textExportShareBtn, selfTestBtn;
    TextView selfTestStatus;
    SharedPreferences prefs;
    Uri exportShareUri;
    String exportShareMime;
    boolean selfTesting = false;
    TextView textExportStatus, textStoreStatus;
    TextView exportStatus;                 // 导出进度/结果显示到哪个面板（文件页 fileInfo 或文字页 textExportStatus）
    Uri textUri; String textMime;
    Uri recvUri;
    String recvMime;
    Runnable pendingPermRun;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        // v1.7：记住上次的格子边长 / 每帧停留 / 位数 / 导出重复次数
        prefs = getSharedPreferences(PREF, Context.MODE_PRIVATE);
        cellPref = prefs.getInt("cell", cellPref);
        holdMs = prefs.getInt("hold", holdMs);
        computeBits = prefs.getInt("bits", computeBits);
        repeatPref = prefs.getInt("repeat", repeatPref);
        boolean validCell = false;
        for (int c : CELLS) if (c == cellPref) validCell = true;
        if (!validCell) cellPref = 1;
        boolean validHold = false;
        for (int h : HOLDS) if (h == holdMs) validHold = true;
        if (!validHold) holdMs = 450;
        boolean validBits = false;
        for (int b : BITS) if (b == computeBits) validBits = true;
        if (!validBits) computeBits = 16;
        if (repeatPref != 2 && repeatPref != 3) repeatPref = 3;
        buildUi();
        detectDisplay();
        refreshScreenInfo();
        setMode(0);
    }

    // ============================================================ 屏幕像素检测
    private void detectDisplay() {
        WindowManager wm = getWindowManager();
        int w, h;
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            w = b.width();
            h = b.height();
        } else {
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        // 应用锁横屏：如果设备上报的是竖屏原始尺寸，交换成长边在前
        if (w < h) {
            int t = w;
            w = h;
            h = t;
        }
        fullW = w;
        fullH = h;
        dpi = getResources().getDisplayMetrics().densityDpi;
        try {
            refreshHz = wm.getDefaultDisplay().getRefreshRate();
        } catch (Exception e) {
            refreshHz = 60f;
        }
    }

    /** 选一个当前屏幕能放下的几何：优先 cellPref，放不下就逐级减小格子。 */
    private FrameCodec.Geom geomFor(int w, int h, int cellWanted) {
        for (int c = cellWanted; c >= 1; c--) {
            try {
                return new FrameCodec.Geom(w, h, c);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String geomLine(FrameCodec.Geom g) {
        if (g == null) return "";
        return "→ 格子 " + g.cell + " px · 网格 " + g.cols + "×" + g.rows + "（" + (g.rows * g.cols) + " 格）· "
                + g.kData + " B/帧（" + g.nBlocks + " 块 RS）· 最多 " + FrameCodec.MAX_FRAMES + " 帧";
    }

    /** 全屏播放时的画布高度 = 屏幕像素高 − 顶部 30dp 状态条（状态条在画布之外，不遮挡白框）。 */
    private int canvasH() {
        return Math.max(240, fullH - dp(30));
    }

    private void refreshScreenInfo() {
        FrameCodec.Geom g = geomFor(fullW, canvasH(), cellPref);
        String s = String.format(Locale.US,
                "已识别屏幕：%d × %d px · %d dpi · %.0f Hz（全屏画布 %d × %d）\n%s",
                fullW, fullH, dpi, refreshHz, fullW, canvasH(), geomLine(g));
        if (g != null) {
            long t = Math.max(1, g.cell);
            s += "\n单帧 1 bit/格；1 格占 " + (t * t) + " 个设备像素（屏幕像素利用率 " + String.format(Locale.US, "%.0f%%", 100.0 / (t * t))
                    + "；1 px = 每个 LED 都用上，需要 50MP 高像素模式贴近拍；普通 12MP 相机建议 4~8 px）";
        }
        screenInfo.setText(s);
        updatePendingInfo();
    }

    // ============================================================ UI 构建
    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int fill, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private TextView tv(String text, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    private Button btn(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(primary ? 0xFF0F1116 : C_FG);
        b.setBackground(round(primary ? C_ACC : C_CHIP_OFF, 10, primary ? C_ACC : 0xFF303848, 1));
        b.setStateListAnimator(null);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        return b;
    }

    private TextView chip(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(6), dp(12), dp(6));
        return t;
    }

    private void styleChip(TextView t, boolean on) {
        t.setTextColor(on ? 0xFF0F1116 : 0xFFC9C9D4);
        t.setBackground(round(on ? C_ACC : C_CHIP_OFF, 16, on ? C_ACC : 0xFF303848, 1));
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(C_BG);

        mainBox = new LinearLayout(this);
        mainBox.setOrientation(LinearLayout.VERTICAL);
        mainBox.setPadding(dp(14), dp(10), dp(14), dp(10));

        // 标题区（横屏高度有限，压成两行）
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = tv("屏幕芯片  ScreenChip", 18, C_FG);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        titleBox.addView(title);
        titleBox.addView(tv("手机屏幕 = 一块“原生像素”的并行存储 / 运算面板；另一台手机拍照当读卡器", 10, C_SUB));
        mainBox.addView(titleBox);

        screenInfo = tv("", 10.5f, C_ACC);
        screenInfo.setLineSpacing(0, 1.0f);
        screenInfo.setPadding(0, dp(2), 0, dp(4));
        mainBox.addView(screenInfo);

        // 标签栏
        tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"文件", "文字", "计算", "接收", "说明"};
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            TextView t = tv(names[i], 14, C_FG);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(4), dp(7), dp(4), dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    setMode(idx);
                }
            });
            tabs[i] = t;
            tabRow.addView(t, lp);
        }
        mainBox.addView(tabRow);

        panelHost = new FrameLayout(this);
        mainBox.addView(panelHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        panels[0] = wrapScroll(buildFilePanel());
        panels[1] = wrapScroll(buildTextPanel());
        panels[2] = wrapScroll(buildComputePanel());
        panels[3] = wrapScroll(buildRecvPanel());
        panels[4] = buildAboutPanel();
        for (View p : panels) {
            panelHost.addView(p, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addView(mainBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 播放层：顶部状态条 + PixelView（互不遮挡，白框完整可见）
        playOverlay = new FrameLayout(this);
        playOverlay.setBackgroundColor(Color.BLACK);
        playOverlay.setVisibility(View.GONE);
        LinearLayout playCol = new LinearLayout(this);
        playCol.setOrientation(LinearLayout.VERTICAL);
        playCol.setBackgroundColor(Color.BLACK);
        playBadge = tv("", 12, 0xFFB8BCC8);
        playBadge.setPadding(dp(10), 0, dp(10), 0);
        playBadge.setGravity(Gravity.CENTER_VERTICAL);
        playBadge.setSingleLine(true);
        playCol.addView(playBadge, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));
        pixelView = new PixelView(this);
        playCol.addView(pixelView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        playOverlay.addView(playCol, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        playOverlay.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                stopPlay();
            }
        });
        root.addView(playOverlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private View buildFilePanel() {
        LinearLayout p = vbox();
        p.addView(tv("① 选一个文件（≤24 MB 预读）：App 先自动做 DEFLATE 压缩（文本/代码/JSON 常能压到 1/3 以下，压不小就原样），再切成多帧、每帧做 Reed-Solomon 纠错，按屏幕原生像素画成白框像素网格；当前格子装不下会自动调小格子。\n② 全屏循环播放；另一台手机用本 App 的「接收」页（或电脑上的 phone_receiver.py）对着屏幕拍照/录像即可读回，接收端自动识别网格尺寸。\n③ 也可以把像素帧直接导出成 H.264 MP4 视频（发给别人 / 存下来），之后在「接收」页“从视频文件解析”把文件原样解回来。", 12, C_SUB));

        Button pick = btn("① 选择文件（本机存储）", false);
        pick.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pickFile();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        p.addView(pick, lp);

        fileInfo = tv("还没有选择文件。", 12, C_FG);
        fileInfo.setPadding(0, dp(8), 0, dp(4));
        p.addView(fileInfo);

        // 格子边长
        cellRow = new LinearLayout(this);
        cellRow.setOrientation(LinearLayout.HORIZONTAL);
        cellRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView lab = tv("格子边长：", 12, C_SUB);
        cellRow.addView(lab);
        for (int i = 0; i < CELLS.length; i++) {
            final int c = CELLS[i];
            TextView t = chip(c + " px");
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    cellPref = c;
                    prefs.edit().putInt("cell", c).apply();
                    refreshChips();
                    refreshScreenInfo();
                    toast("已记住：格子 " + c + " px（下次打开仍用这个设置）");
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(dp(3), 0, dp(3), 0);
            cellRow.addView(t, clp);
        }
        p.addView(cellRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holdRow = new LinearLayout(this);
        holdRow.setOrientation(LinearLayout.HORIZONTAL);
        holdRow.setGravity(Gravity.CENTER_VERTICAL);
        holdRow.addView(tv("每帧停留：", 12, C_SUB));
        for (int i = 0; i < HOLDS.length; i++) {
            final int h = HOLDS[i];
            TextView t = chip(String.format(Locale.US, "%.2f s", h / 1000f));
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    holdMs = h;
                    prefs.edit().putInt("hold", h).apply();
                    refreshChips();
                    updatePendingInfo();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(dp(3), 0, dp(3), 0);
            holdRow.addView(t, clp);
        }
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(0, dp(6), 0, 0);
        p.addView(holdRow, hlp);

        // v1.7：导出 MP4 时每帧重复次数（2 次 = 200 ms，视频更小；3 次 = 300 ms，更稳）
        repRow = new LinearLayout(this);
        repRow.setOrientation(LinearLayout.HORIZONTAL);
        repRow.setGravity(Gravity.CENTER_VERTICAL);
        repRow.addView(tv("导出 MP4 每帧重复：", 12, C_SUB));
        for (int i = 0; i < REPS.length; i++) {
            final int rp = REPS[i];
            TextView t = chip(rp + " 次（" + (rp * 100) + " ms）");
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    repeatPref = rp;
                    prefs.edit().putInt("repeat", rp).apply();
                    refreshChips();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(dp(3), 0, dp(3), 0);
            repRow.addView(t, clp);
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(6), 0, 0);
        p.addView(repRow, rlp);

        Button play = btn("② 全屏播放 ▶", true);
        play.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startPlay();
            }
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMargins(0, dp(10), 0, 0);
        p.addView(play, plp);

        exportBtn = btn("③ 导出成 MP4 视频 ⤓（H.264，可再导入解析）", false);
        exportBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                exportStatus = fileInfo;
                startExportVideo();
            }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.setMargins(0, dp(6), 0, 0);
        p.addView(exportBtn, elp);

        exportShareBtn = btn("分享 / 发送导出的 MP4 ↗", true);
        exportShareBtn.setVisibility(View.GONE);
        exportShareBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!VideoIo.share(MainActivity.this, exportShareUri, exportShareMime)) {
                    toast("请到相册或文件管理 Movies/ScreenChip 里查看/分享这个视频");
                }
            }
        });
        LinearLayout.LayoutParams eslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        eslp.setMargins(0, dp(6), 0, 0);
        p.addView(exportShareBtn, eslp);

        p.addView(tv("提示：格子越小容量越大但越难拍清。1 px/格 = 每个 LED 1 bit，全屏 2400×1080 一帧 265 KiB、16 帧 4.1 MB，但要 50MP 高像素模式贴近（约 12 cm）且镜头很锐才能读回；2 px/格（63 KiB/帧）在 50MP 下比较稳；普通 12MP 相机选 4~8 px、距离 13~25 cm。全屏后点一下屏幕即停止。", 11, C_SUB));
        return p;
    }

    private View buildTextPanel() {
        LinearLayout p = vbox();
        p.addView(tv("输入一段文字（按 UTF-8 存成 note.txt），编码成全屏像素帧播放。手机上几 KB 的文字 1 帧就够。", 12, C_SUB));
        etText = new EditText(this);
        etText.setText("把屏幕当芯片：这段文字现在存在手机屏幕的像素格子里，由另一台手机的相机读回去。\n—— ScreenChip");
        etText.setTextSize(14);
        etText.setTextColor(C_FG);
        etText.setHintTextColor(C_SUB);
        etText.setBackground(round(C_PANEL, 8, 0xFF303848, 1));
        etText.setPadding(dp(10), dp(8), dp(10), dp(8));
        etText.setGravity(Gravity.TOP);
        etText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        etText.setMinLines(4);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        p.addView(etText, lp);

        textInfo = tv("", 12, C_SUB);
        textInfo.setPadding(0, dp(6), 0, dp(2));
        p.addView(textInfo);

        Button gen = btn("生成并全屏播放 ▶", true);
        gen.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String s = etText.getText().toString();
                if (s.length() == 0) {
                    toast("先输入一些文字");
                    return;
                }
                byte[] data = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                pendingName = "note.txt";
                pendingData = data;
                updatePendingInfo();
                startPlay();
            }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMargins(0, dp(8), 0, 0);
        p.addView(gen, glp);

        // v1.6：文字也能导出——编码成 MP4 存进相册（可再解析）／存成 note.txt 到「下载」
        textExportBtn = btn("导出成 MP4 视频 ⤓（H.264，存进相册，可再导入解析）", false);
        textExportBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!prepareText()) return;
                exportStatus = textExportStatus;
                startExportVideo();
            }
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(0, dp(6), 0, 0);
        p.addView(textExportBtn, tlp);

        textExportStatus = tv("", 12, C_FG);
        textExportStatus.setPadding(0, dp(6), 0, dp(2));
        p.addView(textExportStatus);

        textExportShareBtn = btn("分享 / 发送导出的 MP4 ↗", true);
        textExportShareBtn.setVisibility(View.GONE);
        textExportShareBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!VideoIo.share(MainActivity.this, exportShareUri, exportShareMime)) {
                    toast("请到相册或文件管理 Movies/ScreenChip 里查看/分享这个视频");
                }
            }
        });
        LinearLayout.LayoutParams tslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tslp.setMargins(0, dp(6), 0, 0);
        p.addView(textExportShareBtn, tslp);

        textSaveBtn = btn("存成 note.txt 到「下载」⤓（Download/ScreenChip）", false);
        textSaveBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!prepareText()) return;
                if (needWritePermFirst(new Runnable() {
                    public void run() {
                        textSaveBtn.performClick();
                    }
                })) return;
                VideoIo.Published pub = VideoIo.publishFile(MainActivity.this, "note.txt", pendingData);
                if (pub.ok) {
                    textUri = pub.uri;
                    textMime = pub.mime;
                    textStoreStatus.setText("✓ 已保存到 " + pub.kind + "：" + pub.relativePath + "（" + pendingData.length + " 字节，UTF-8）");
                    textShareBtn.setVisibility(pub.uri != null && "content".equals(pub.uri.getScheme()) ? View.VISIBLE : View.GONE);
                    toast("note.txt 已保存");
                } else {
                    textShareBtn.setVisibility(View.GONE);
                    textStoreStatus.setText("⚠ 未能写入「下载」目录（Android 7~9 需要存储权限）");
                    toast("保存失败：没有存储权限或系统拒绝");
                }
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(0, dp(6), 0, 0);
        p.addView(textSaveBtn, slp);

        textStoreStatus = tv("", 12, C_FG);
        textStoreStatus.setPadding(0, dp(6), 0, dp(2));
        p.addView(textStoreStatus);

        textShareBtn = btn("分享 / 发送 note.txt ↗", false);
        textShareBtn.setVisibility(View.GONE);
        textShareBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!VideoIo.share(MainActivity.this, textUri, textMime)) {
                    toast("请到文件管理「下载」→ Download/ScreenChip 查看/发送 note.txt");
                }
            }
        });
        p.addView(textShareBtn);
        return p;
    }

    /** 把文字页输入框里的文字装进“待发送”（UTF-8 → note.txt）；空内容返回 false。 */
    private boolean prepareText() {
        String s = etText.getText().toString();
        if (s.length() == 0) {
            toast("先输入一些文字");
            return false;
        }
        pendingName = "note.txt";
        pendingData = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        updatePendingInfo();
        return true;
    }

    private View buildComputePanel() {
        LinearLayout p = vbox();
        p.addView(tv("屏幕元胞自动机加法器：每个格子是一个 1 bit 元胞，列 = 一个二进制位，行 = A / B / 进位 / 和 / 完成。一帧 = 一个时钟节拍，进位波从最低位（最右列）向最高位爬一格；节拍之间的状态只存在像素网格里。", 12, C_SUB));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        etA = numEdit("12345");
        etB = numEdit("6789");
        row.addView(etA, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView plus = tv(" + ", 20, C_FG);
        row.addView(plus);
        row.addView(etB, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(8), 0, 0);
        p.addView(row, rlp);

        bitRow = new LinearLayout(this);
        bitRow.setOrientation(LinearLayout.HORIZONTAL);
        bitRow.setGravity(Gravity.CENTER_VERTICAL);
        bitRow.addView(tv("位宽：", 12, C_SUB));
        for (int i = 0; i < BITS.length; i++) {
            final int b = BITS[i];
            TextView t = chip(b + " 位");
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    computeBits = b;
                    prefs.edit().putInt("bits", b).apply();
                    refreshChips();
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            clp.setMargins(dp(3), 0, dp(3), 0);
            bitRow.addView(t, clp);
        }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(6), 0, 0);
        p.addView(bitRow, blp);

        Button go = btn("开始计算 ▶（循环演示）", true);
        go.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startCompute();
            }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.setMargins(0, dp(8), 0, dp(4));
        p.addView(go, glp);

        computeStatus = tv("输入两个非负整数，点“开始计算”。", 13, C_FG);
        p.addView(computeStatus);

        adderView = new AdderView(this);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190));
        alp.setMargins(0, dp(4), 0, dp(6));
        p.addView(adderView, alp);
        return p;
    }

    private EditText numEdit(String def) {
        EditText e = new EditText(this);
        e.setText(def);
        e.setTextSize(15);
        e.setTextColor(C_FG);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setBackground(round(C_PANEL, 8, 0xFF303848, 1));
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        return e;
    }


    private View buildRecvPanel() {
        LinearLayout p = vbox();
        p.addView(tv("「接收」= 用本机相机当读卡器：另一台手机全屏播放像素帧，本 App 打开后置摄像头实时解码（自动识别格子大小/列数/行数，自动纠错），收齐全部帧后还原文件并校验 SHA-256。", 12, C_SUB));
        Button open = btn("打开相机扫屏解码 📷", true);
        open.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, CamActivity.class));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        p.addView(open, lp);

        Button imp = btn("从视频文件解析 🎞（选一个 MP4 / 录屏 / 拍屏视频）", false);
        imp.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pickVideo();
            }
        });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, dp(8), 0, 0);
        p.addView(imp, ilp);

        // v1.7：从相册选一张屏幕照片/截图直接解析（单帧文件可直接还原）
        Button impImg = btn("从图片解析 🖼（相册选一张屏幕截图 / 拍屏照片，单帧文件可直接还原）", false);
        impImg.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pickImage();
            }
        });
        LinearLayout.LayoutParams iilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        iilp.setMargins(0, dp(8), 0, 0);
        p.addView(impImg, iilp);

        // v1.7：本机自检（不经过相机/相册：同进程把当前待发送内容编码成像素帧再解码校验）
        selfTestBtn = btn("本机自检 🔧（不用第二台手机：编码 → 像素帧 → CamDecoder 解码 → SHA-256 比对）", false);
        selfTestBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                runSelfTest();
            }
        });
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.setMargins(0, dp(8), 0, 0);
        p.addView(selfTestBtn, stlp);

        selfTestStatus = tv("", 12, C_FG);
        selfTestStatus.setPadding(0, dp(6), 0, dp(2));
        p.addView(selfTestStatus);

        recvStatus = tv("", 12, C_FG);
        recvStatus.setPadding(0, dp(8), 0, dp(6));
        p.addView(recvStatus);

        recvShareBtn = btn("分享 / 发送还原出的文件 ↗", true);
        recvShareBtn.setVisibility(View.GONE);
        recvShareBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!VideoIo.share(MainActivity.this, recvUri, recvMime)) {
                    toast("当前系统上文件已保存到公共目录，请到文件管理/相册里查看");
                }
            }
        });
        p.addView(recvShareBtn);

        p.addView(tv("视频解析怎么工作：\n· 用系统 MediaMetadataRetriever 每 100 ms 取一帧（并校正旋转元数据）→ 转灰度 → 指纹去重（跳过屏幕没换帧的重复取样）→ 与相机解码同一份 CamDecoder：Otsu → 亚像素四角 → 单应性拉正 → 盲同步 → 逐格采样 → RS 纠错 → 收齐 n 帧后拼回文件并校验 SHA-256。\n· 能解析：App 自己导出的 MP4、对全屏播放的录屏、另一台手机拍的屏幕视频（越清晰越好）。每张屏幕帧在视频里停留 ≥200 ms（导出默认每帧重复 3 次 @10 fps = 300 ms），整段视频即可完整解回。", 11, C_SUB));

        p.addView(tv("能读到什么取决于相机：\n· 12 MP 主摄（4032×3024 的 YUV 流）：屏幕占满画面时约 1.7 相机像素/屏幕像素 → cell 4 px 可读（约 6.7 相机像素/格），8 px 很轻松，更远/更糊也能读。\n· 1~2 px 的小格需要 50 MP 高像素（8160 px 宽）且近距离（约 12 cm）——手机相机的 YUV 预览流一般给不到 50 MP，所以本页最实用的还是 4~8 px 格；1~2 px 可用 50 MP 照片 + phone_receiver.py 在电脑上解。\n· 相机流分辨率取本机支持的最大 YUV 尺寸（上限约 13 MP）；解码约 0.3~1 秒/帧，编码端每帧停留 450 ms 时请多等几轮。", 11, C_SUB));
        return p;
    }

    private View buildAboutPanel() {
        ScrollView sv = new ScrollView(this);
        TextView t = tv("", 12, 0xFFC9C9D4);
        t.setPadding(0, dp(8), 0, 0);
        t.setText("【屏幕帧格式 v2（几何自适应）】\n"
                + "· 读出本机窗口的真实像素尺寸 W×H（例如 2400×1080），格子边长 c 可选 1 / 2 / 4 / 6 / 8 / 12 px，默认 1 px。\n"
                + "· 网格 cols = W/c − 32，rows = H/c − 32；外黑边 6c、白色定位框 4c、黑隔断 6c。\n"
                + "· 每个格子占 c×c 个设备像素、存 1 bit；c=1 时每个屏幕像素都是 1 bit（屏幕像素利用率 100%），2400×1080 一帧 265 KiB、16 帧 4.1 MB；c=4 时一帧 14.7 KiB。\n"
                + "· 1:1 原生绘制、不缩放；帧头 128 bit：magic 0xC0DE、帧号、总帧数、载荷比特数、CRC32、cols、rows、tag 0xA2。\n"
                + "· 载荷：分块 Reed-Solomon(255,223) 纠错码，每帧 12.5% 校验开销；文件清单：文件名 + 长度 + SHA-256 + 数据；最多 16 帧。\n\n"
                + "【接收端】\n"
                + "· 本 App「接收」页：Camera2 取 YUV 帧的 Y 通道 → Otsu 二值化 → 亮边界点 PCA 直线拟合求亚像素四角 → 单应性拉正 → 盲同步枚举 cols 读帧头 → 逐格 5 点采样 + 21×21 局部归一化 → RS 纠错 → 拼回文件（SHA-256 校验）→ 写到 Android/data/com.screenchip.app/files/Download/ScreenChip/。\n"
                + "· 电脑端：python3 src/phone_receiver.py 你的照片_or_录像.mp4 -o recovered（同样自动识别几何）。\n\n"
                + "【全像素到底能不能读到（实测，模拟）】\n"
                + "· 1 px/格：50MP 高像素（3.4 相机像素/屏幕像素）且镜头模糊 σ≤0.5 相机像素、距离约 11.6 cm 时可解（SER 0）；σ=1.0 时 SER 1.4~3.4% 失败；50MP 下距离 13 cm 也失败（3.0 相机像素/格 不够）。12MP 相机最多 1.68 相机像素/屏幕像素，1 px 格必然读不出。\n"
                + "· 2 px/格：50MP 11.6~15 cm、σ≤1.0 稳定可解（SER 0），一帧 63 KiB、16 帧 1.0 MB。\n"
                + "· 4 px/格：12MP 主摄 13~20 cm、带 0.8° 滚转 + 0.4° 俯仰也能解（App 内相机解码已用模拟照片验证）。\n"
                + "· 结论：想“把每个 LED 都用上”就用 1 px/格，但只有 50MP 高像素 + 很近 + 很锐才读得回；日常最实用的是 2~8 px。\n\n"
                + "【计算模式】\n"
                + "元胞自动机加法器：24 位加法 = 24 个节拍 = 24 帧；60 Hz 下约 2.5 次/秒。\n\n"
                + "【文件压缩与自动选格（v1.3）】\n"
                + "· 选文件后 App 自动用 raw DEFLATE（RFC 1951，与 Python zlib -15 一致）压缩；压缩后能小 12 字节以上才用，否则原样存（SC1 旧格式）。\n"
                + "· 压缩后的清单格式叫 SC2：\"SC2\\0\" + u16 名长 + 名字 + u32 原始长 + sha256(原始数据) + u8 方法(0 原样/1 DEFLATE) + u32 载荷长 + 载荷；sha256 永远对原始文件校验，解压后比对。新接收端（v1.3 / Python）两种头都认；旧接收端只认 SC1（未压缩）——所以压不动的文件仍能被 v1.0~v1.2 读。\n"
                + "· 当前格子装不下会自动往下调小格子（容量变大）直到 1 px；还装不下才报错。预读上限 24 MB。\n"
                + "· 实测压缩比：35 KB 中文文本 35,400→254 字节（0.7%）；12 KB JSON 12,290→978 字节；35 KB PNG 35,317→29,454 字节（PNG 本身已压缩，省 16.6%）；5 KB 随机数据压不动保持原样。\n\n"
                + "【视频导出 / 导入解析（v1.2）】\n"
                + "· 导出：在「文件」页点“导出成 MP4 视频”。App 把像素帧按视频尺寸（屏幕尺寸向下对齐 16，并自动适配本机 H.264 编码器支持的尺寸/颜色格式）重算几何（cols/rows/cell 都写进帧头），逐帧渲染后经 MediaCodec 编成 H.264 / yuv420p / 每 1 秒一个关键帧；成品会同时放进系统「相册 / 视频」（Android 10+ 用 MediaStore 写入 Movies/ScreenChip/<名字>.mp4，不需要权限；Android 7~9 写公共目录 Movies/ScreenChip 并通知相册扫描），应用目录 Android/data/com.screenchip.app/files/Movies/ScreenChip/ 里也留一份副本。10 fps，每张屏幕帧重复 3 次 = 停留 300 ms；码率约 6 bit/像素/秒（1920×1080@10fps 约 12 Mbps）。\n"
                + "· 文字导出（v1.6）：「文字」页除了“生成并全屏播放”，还有“导出成 MP4 视频”（note.txt 编成 H.264 视频存进相册 Movies/ScreenChip，可再导入解析）和“存成 note.txt 到「下载」”（Download/ScreenChip，可分享/发送）。\n"
                + "· 导入：「接收」页点“从视频文件解析”，用系统选择器选 MP4/录屏/拍屏视频。MediaMetadataRetriever 每 100 ms 取一帧（按旋转元数据纠正方向）→ 灰度 → 指纹去重 → CamDecoder（与相机解码同一份：Otsu、PCA 亚像素四角、单应性拉正、盲同步、逐格采样、RS 纠错）→ 收齐 n 帧 → FrameCodec.assemble + SHA-256。\n"
                + "· 还原出的文件放在哪（v1.5）：图片 → 相册 Pictures/ScreenChip；视频 → 相册 Movies/ScreenChip；音频 → 音乐 Music/ScreenChip；其余文件（txt/json/bin/zip…）→ 文件管理「下载」Download/ScreenChip（Android 10+ 用 MediaStore 写入，不需要权限；Android 7~9 需存储权限写公共目录）。界面会写出确切路径，并有“分享 / 发送”按钮可直接发给别的 App；应用目录里另留一份副本。相机解码页（接收）同样如此。\n"
                + "· 实测（桌面用 ffmpeg libx264 做同样的 H.264 MP4，再用 App 同一份 CamDecoder 解析）：1920×1080、cell=4 px（每帧 11.6 KB）在 3 / 8 / 20 Mbps 下都能完整还原；cell=2 px 在 8 / 20 Mbps 通过；cell=1 px 因每格只有 1 像素，8 Mbps 已糊到解不出、20 Mbps 勉强通过——导出视频建议用 2 px 或 4 px 格。\n\n"
                + "【v1.7 优化】\n"
                + "· 解析失败诊断：CamDecoder 在每一步失败时记录原因（亮区占比异常 / 找不到白框边界 / 白框太小 / 透视拉正失败 / 帧头盲同步失败 / 帧 CRC 校验失败），视频解析与图片解析的失败消息里直接写出「最后一次未解出的原因」；相机页在还没收到任何帧时也会每 1.5 s 提示最近一次失败原因。\n"
                + "· 本机自检：「接收」页“本机自检 🔧”——不经过相机和相册，把当前待发送文件（没选文件就用内置样例文字）按当前屏幕编码 → 逐帧渲染 → 交给与相机/视频解析同一份 CamDecoder 解码 → 拼装并比对 SHA-256，逐帧报告 ✓/✗ 与原因、耗时；一个手机就能验证全链路。\n"
                + "· 从图片解析：「接收」页“从图片解析 🖼”——相册选一张屏幕截图/拍屏照片（EXIF 旋转自动校正），单帧文件可直接还原并发布到相册/下载；多帧文件会告诉你这是第几帧/共几帧，仍需用视频解析。\n"
                + "· 记住设置：格子边长 / 每帧停留 / 位数 / 导出重复次数用 SharedPreferences 记住，下次打开沿用。\n"
                + "· 导出选项与分享：文件页可选导出 MP4 每帧重复 2 次（200 ms，视频更小）或 3 次（300 ms，更稳）；导出成功后文件页/文字页出现“分享 / 发送导出的 MP4 ↗”按钮（Android 10+ content:// 有效）。\n"
                + "· 视频解析提速：按「200 ms 粗扫 → 100 ms 标准 → 50 ms 细扫」三段进行，粗扫收齐即结束（取样约省一半）；标准步长仍一帧都没识别到就不再细扫。\n"
                + "· 相机解码体验：变焦 1×/2×/3×（SCALER_CROP_REGION）、锁定/解锁曝光与对焦、每收到一帧震动 45 ms 反馈。\n\n"
                + "ScreenChip 1.7 · 纯本地离线运行 · 不上传任何数据 · 仅「接收」页需要相机权限和震动权限（文件/视频/图片通过系统选择器授权读取）");
        sv.addView(t);
        return sv;
    }

    private ScrollView wrapScroll(View content) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(content, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(0, dp(8), 0, 0);
        return l;
    }

    private void refreshChips() {
        int n = cellRow.getChildCount();
        for (int i = 1; i < n; i++) styleChip((TextView) cellRow.getChildAt(i), CELLS[i - 1] == cellPref);
        for (int i = 1; i < holdRow.getChildCount(); i++) styleChip((TextView) holdRow.getChildAt(i), HOLDS[i - 1] == holdMs);
        for (int i = 1; i < bitRow.getChildCount(); i++) styleChip((TextView) bitRow.getChildAt(i), BITS[i - 1] == computeBits);
        if (repRow != null) for (int i = 1; i < repRow.getChildCount(); i++) styleChip((TextView) repRow.getChildAt(i), REPS[i - 1] == repeatPref);
    }

    private void setMode(int m) {
        if (mode == 2 && m != 2) {
            autoLoop = false;
            ui.removeCallbacks(computeStep);
            ui.removeCallbacks(computeRestart);
        }
        mode = m;
        for (int i = 0; i < 5; i++) {
            panels[i].setVisibility(i == m ? View.VISIBLE : View.GONE);
            tabs[i].setTextColor(i == m ? 0xFF0F1116 : 0xFFC9C9D4);
            tabs[i].setBackground(round(i == m ? C_ACC : C_CHIP_OFF, 18, 0, 0));
            tabs[i].setTypeface(null, i == m ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        refreshChips();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ============================================================ 文件选择
    private void pickFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            toast("系统没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_VIDEO) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) startImportVideo(data.getData());
            return;
        }
        if (requestCode == REQ_PICK_IMAGE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) startImportImage(data.getData());
            return;
        }
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String name = "file.bin";
        try {
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int ci = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && ci >= 0) {
                    String nm = c.getString(ci);
                    if (nm != null && nm.length() > 0) name = nm;
                }
                c.close();
            }
        } catch (Exception ignored) {
        }
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) {
                toast("打不开这个文件");
                return;
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            boolean tooBig = false;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 24 * 1024 * 1024) {         // 24 MB 预读上限，防内存爆（实际能装多少由压缩后大小 + 16 帧容量决定）
                    tooBig = true;
                    break;
                }
                bo.write(buf, 0, n);
            }
            in.close();
            if (tooBig) {
                toast("文件超过 24 MB 预读上限，请选更小的文件");
                return;
            }
            pendingName = name;
            pendingData = bo.toByteArray();
            updatePendingInfo();
        } catch (Exception e) {
            toast("读取失败：" + e.getMessage());
        }
    }

    /** 刷新“待发送文件”的信息：压缩结果、自动选格、帧数、SHA-256 前 16 位、预计时长。 */
    private void updatePendingInfo() {
        if (fileInfo == null) return;
        if (pendingData == null) {
            fileInfo.setText("还没有选择文件。");
            if (textInfo != null) textInfo.setText("");
            return;
        }
        String h = hex16(FrameCodec.sha256(pendingData));
        String base = "文件：" + pendingName + "  ·  原始 " + pendingData.length + " 字节  ·  sha256:" + h;
        // 自动压缩（DEFLATE；压不小就原样）
        FrameCodec.Packed pk = FrameCodec.packPayload(pendingName, pendingData);
        String compLine = pk.method == 1
                ? "\n→ 已自动压缩（DEFLATE）：" + pk.rawBytes + " → " + pk.packedBytes + " 字节（省 "
                + (100 - pk.packedBytes * 100L / Math.max(1, pk.rawBytes)) + "%），校验仍按原始数据 SHA-256"
                : "\n→ 未压缩（DEFLATE 压不小，已压缩过的图片/视频/压缩包属正常），原样存储";
        // 自动挑格子：先按当前设置，装不下就逐档调小（容量变大）直到 1 px
        FrameCodec.Encoded enc = null;
        String err = null;
        for (int c = cellPref; c >= 1; c--) {
            FrameCodec.Geom gg;
            try {
                gg = new FrameCodec.Geom(fullW, canvasH(), c);
            } catch (Exception e) {
                continue;
            }
            try {
                enc = FrameCodec.encodePayload(pendingName, pendingData, pk.payload, gg);
                break;
            } catch (Exception e) {
                err = e.getMessage();
            }
        }
        if (enc == null) {
            fileInfo.setText(base + compLine + "\n✗ " + (err != null ? err : "超出容量")
                    + "\n（已压缩过仍装不下：请换更小的文件；把格子调小可增大每帧容量）");
            if (textInfo != null) textInfo.setText("文字 " + pendingData.length + " 字节（压缩后 " + pk.packedBytes + " 字节）仍然过大，超出 1 px 格 16 帧的上限");
            return;
        }
        FrameCodec.Geom g = enc.geom;
        int n = enc.coded.size();
        float secs = n * holdMs / 1000f;
        String note = g.cell < cellPref
                ? "\n⚠ 当前 " + cellPref + " px 格装不下，已自动降为 " + g.cell + " px 格（点上方格子可手动改）" : "";
        String s = base + compLine + "\n→ 共 " + n + " 帧 · 每帧 " + g.kData + " B 有效载荷 · 格子 " + g.cell + " px（" + g.cols + "×" + g.rows
                + " 格）· 全屏播放一轮约 " + String.format(Locale.US, "%.1f", secs) + " s（全屏每帧停 " + holdMs + " ms）" + note;
        fileInfo.setText(s);
        if (textInfo != null) {
            textInfo.setText("文字 " + pendingData.length + " 字节 → 压缩后 " + pk.packedBytes + " 字节 → " + n + " 帧（格子 " + g.cell
                    + " px，每帧 " + g.kData + " B）" + (pk.method == 1 ? " · 已 DEFLATE 压缩" : " · 未压缩"));
        }
    }

    static String hex16(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8 && i < d.length; i++) sb.append(String.format(Locale.US, "%02x", d[i] & 0xff));
        return sb.toString();
    }

    /** Android 7~9 且没有存储权限时，先申请一次（申请完不管给不给都继续跑 after）；返回 true 表示“已发起申请，调用方先返回”。 */
    private boolean needWritePermFirst(Runnable after) {
        if (Build.VERSION.SDK_INT >= 29 || writePermAsked) return false;
        if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        writePermAsked = true;
        pendingPermRun = after;
        requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_PERM);
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!granted) toast("未给存储权限：只能存到应用目录，相册/下载里看不到");
            Runnable r = pendingPermRun;
            pendingPermRun = null;
            if (r != null) r.run();
        }
    }

    // ============================================================ 视频导出 / 导入解析（v1.2）
    private void setExportButtons(boolean enabled) {
        if (exportBtn != null) exportBtn.setEnabled(enabled);
        if (textExportBtn != null) textExportBtn.setEnabled(enabled);
    }

    /** 把当前待发送的文件/文字按像素帧渲染并编成 H.264 MP4（后台线程）。 */
    private void startExportVideo() {
        if (videoBusy) {
            toast("上一个视频任务还在进行中…");
            return;
        }
        if (pendingData == null) {
            toast("先选择文件，或在“文字”页输入内容");
            return;
        }
        // Android 7~9 写公共相册目录需要存储权限；Android 10+ 走 MediaStore 不需要任何权限
        if (needWritePermFirst(new Runnable() {
            public void run() {
                startExportVideo();
            }
        })) return;
        final String name = pendingName;
        final byte[] data = pendingData;
        final int cell = cellPref;
        videoBusy = true;
        final TextView st = exportStatus != null ? exportStatus : fileInfo;
        setExportButtons(false);
        final long t0 = System.currentTimeMillis();
        st.setText("正在导出 MP4 视频（H.264）…（" + pendingName + "，" + pendingData.length + " 字节，" + repeatPref + " 次/帧）");
        boolean fromFilePanel = (st == fileInfo);
        if (exportShareBtn != null) exportShareBtn.setVisibility(View.GONE);
        if (textExportShareBtn != null) textExportShareBtn.setVisibility(View.GONE);
        new Thread(new Runnable() {
            public void run() {
                try {
                    final VideoIo.ExportResult r = VideoIo.exportMp4(MainActivity.this, name, data, fullW, canvasH(), cell, 10, repeatPref,
                            new VideoIo.Progress() {
                                public void onProgress(final String msg) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            st.setText(msg);
                                        }
                                    });
                                }
                            });
                    final String secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0);
                    ui.post(new Runnable() {
                        public void run() {
                            videoBusy = false;
                            setExportButtons(true);
                            String s = "✓ 视频已导出并保存到相册：" + r.file.getName() + "　" + r.width + "×" + r.height + " px · " + r.fps + " fps · H.264\n"
                                    + "· 几何：格子 " + r.cell + " px · 网格 " + r.cols + "×" + r.rows + " · " + r.frames + " 帧 × 每帧重复 " + r.repeat + " 次（停留 " + (1000 / r.fps * r.repeat) + " ms）\n"
                                    + "· 文件 " + String.format(Locale.US, "%.0f", r.mp4Bytes / 1024.0) + " KB · 编码器 " + r.codec + " · 用时 " + secs + " s\n"
                                    + (r.galleryUri != null
                                        ? "· 相册位置：" + r.galleryName + "（打开系统「相册 / 图库」→ 视频，或「文件管理」→ Movies/ScreenChip 即可看到）\n"
                                        : "· ⚠ 未能发布到相册（" + (Build.VERSION.SDK_INT < 29 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED ? "没有存储权限" : "系统写入失败") + "），只留在应用目录：\n")
                                    + "· 应用目录副本：" + r.file.getAbsolutePath() + "\n"
                                    + "→ 到「接收」页点“从视频文件解析”选这个 MP4（或拷到别的设备再解析）即可还原原文件。"
                                    + (r.cell == 1 ? "\n提示：1 px 格在 H.264 压缩下很容易糊（实测 8 Mbps 会失败，≥20 Mbps 才稳）；导入失败请改用 2 px 或 4 px 格重新导出。" : "");
                            fileInfo.setText(s);
                            exportShareUri = r.galleryUri;
                            exportShareMime = "video/mp4";
                            if (r.galleryUri != null && "content".equals(r.galleryUri.getScheme())) {
                                if (fromFilePanel) exportShareBtn.setVisibility(View.VISIBLE);
                                else textExportShareBtn.setVisibility(View.VISIBLE);
                            }
                            toast("视频导出完成");
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            videoBusy = false;
                            setExportButtons(true);
                            st.setText("✗ 导出视频失败：" + e.getMessage());
                            toast("导出视频失败：" + e.getMessage());
                        }
                    });
                }
            }
        }, "video-export").start();
    }

    private void pickVideo() {
        if (videoBusy) {
            toast("上一个视频任务还在进行中…");
            return;
        }
        if (recvShareBtn != null) recvShareBtn.setVisibility(View.GONE);
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/*");
            startActivityForResult(i, REQ_PICK_VIDEO);
        } catch (Exception e) {
            toast("系统没有可用的文件选择器");
        }
    }

    /** 解析选中的视频（后台线程）：逐帧取样 → CamDecoder → RS → 拼装 → SHA-256 → 写文件。 */
    private void startImportVideo(final Uri uri) {
        if (videoBusy) {
            toast("上一个视频任务还在进行中…");
            return;
        }
        if (needWritePermFirst(new Runnable() {         // Android 7~9 需要存储权限才能把还原文件写进公共目录
            public void run() {
                startImportVideo(uri);
            }
        })) return;
        videoBusy = true;
        setMode(3);
        recvStatus.setText("正在读取视频并解析…（每 100 ms 取一帧，自动识别屏幕帧）");
        final long t0 = System.currentTimeMillis();
        new Thread(new Runnable() {
            public void run() {
                final VideoIo.ImportResult r = VideoIo.importVideo(MainActivity.this, uri, 100, new VideoIo.Progress() {
                    public void onProgress(final String msg) {
                        ui.post(new Runnable() {
                            public void run() {
                                recvStatus.setText(msg);
                            }
                        });
                    }
                });
                final String secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0);
                ui.post(new Runnable() {
                    public void run() {
                        videoBusy = false;
                        recvStatus.setText(r.message + "\n（取样 " + r.samples + " 帧 → 去重后解 " + r.distinct + " 次 → 解出 " + r.decodedFrames + " 帧次，用时 " + secs + " s）");
                        if (r.published != null && r.published.uri != null) {
                            recvUri = r.published.uri;
                            recvMime = r.published.mime;
                            recvShareBtn.setVisibility("content".equals(recvUri.getScheme()) ? View.VISIBLE : View.GONE);
                        } else {
                            recvShareBtn.setVisibility(View.GONE);
                        }
                        toast(r.ok ? "视频解析成功，文件已保存" : "视频解析未完成");
                    }
                });
            }
        }, "video-import").start();
    }

    private void pickImage() {
        if (videoBusy) {
            toast("上一个解析任务还在进行中…");
            return;
        }
        if (recvShareBtn != null) recvShareBtn.setVisibility(View.GONE);
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            startActivityForResult(i, REQ_PICK_IMAGE);
        } catch (Exception e) {
            toast("系统没有可用的图片选择器");
        }
    }

    /** 解析选中的图片（后台线程）：解码位图+EXIF 旋转 → CamDecoder → 单帧清单 → SHA-256 → 发布到公共目录。 */
    private void startImportImage(final Uri uri) {
        if (videoBusy) {
            toast("上一个解析任务还在进行中…");
            return;
        }
        if (needWritePermFirst(new Runnable() {
            public void run() {
                startImportImage(uri);
            }
        })) return;
        videoBusy = true;
        setMode(3);
        recvStatus.setText("正在读取图片并解析…（定位白框 → 盲同步 → 采样 → RS 纠错）");
        final long t0 = System.currentTimeMillis();
        new Thread(new Runnable() {
            public void run() {
                final VideoIo.ImportResult r = VideoIo.importImage(MainActivity.this, uri, new VideoIo.Progress() {
                    public void onProgress(final String msg) {
                        ui.post(new Runnable() {
                            public void run() {
                                recvStatus.setText(msg);
                            }
                        });
                    }
                });
                final String secs = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0);
                ui.post(new Runnable() {
                    public void run() {
                        videoBusy = false;
                        recvStatus.setText(r.message + "\n（用时 " + secs + " s）");
                        if (r.published != null && r.published.uri != null) {
                            recvUri = r.published.uri;
                            recvMime = r.published.mime;
                            recvShareBtn.setVisibility("content".equals(recvUri.getScheme()) ? View.VISIBLE : View.GONE);
                        } else {
                            recvShareBtn.setVisibility(View.GONE);
                        }
                        toast(r.ok ? "图片解析成功，文件已保存" : "图片解析未完成");
                    }
                });
            }
        }, "image-import").start();
    }

    /**
     * v1.7 本机自检：不经过相机、不经过相册。把当前待发送文件（没选文件就用一段内置样例文字）按当前屏幕几何
     * 编码成像素帧（自动压缩 + 自动降格），逐帧渲染成 ARGB 再转灰度，交给与相机/视频解析同一份 CamDecoder 解码，
     * 最后拼装并比对 SHA-256，报告每一帧是否成功及失败原因。
     */
    private void runSelfTest() {
        if (selfTesting) {
            toast("自检还在进行中…");
            return;
        }
        selfTesting = true;
        if (selfTestBtn != null) selfTestBtn.setEnabled(false);
        final boolean usedPending = pendingData != null;
        final String name;
        final byte[] data;
        if (usedPending) {
            name = pendingName;
            data = pendingData;
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append("ScreenChip 本机自检样例文字（没有选择文件时使用）：\n");
            for (int i = 0; i < 40; i++) sb.append("第 ").append(i + 1).append(" 行：把屏幕像素当作 1 bit 存储单元——ScreenChip self-test.\n");
            name = "selftest.txt";
            data = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
        selfTestStatus.setText("正在自检「" + name + "」（" + data.length + " 字节，像素 " + fullW + "×" + canvasH() + "，格子偏好 " + cellPref + " px）…\n① 编码 + 压缩 → ② 逐帧渲染 → ③ CamDecoder 解码 → ④ 拼装并比对 SHA-256");
        new Thread(new Runnable() {
            public void run() {
                final StringBuilder out = new StringBuilder();
                boolean ok = false;
                try {
                    final long t0 = System.currentTimeMillis();
                    FrameCodec.Encoded enc = FrameCodec.encodeAuto(name, data, fullW, canvasH(), cellPref);
                    FrameCodec.Geom g = enc.geom;
                    int n = enc.coded.size();
                    long tEnc = System.currentTimeMillis() - t0;
                    int[] px = new int[g.canvasW * g.canvasH];
                    byte[] gray = new byte[g.canvasW * g.canvasH];
                    CamDecoder dec = new CamDecoder();
                    java.util.TreeMap<Integer, byte[]> frames = new java.util.TreeMap<>();
                    int fail = 0;
                    String lastWhy = "";
                    StringBuilder perFrame = new StringBuilder();
                    for (int i = 0; i < n; i++) {
                        FrameCodec.renderFrame(enc.coded.get(i), i, n, g, px);
                        for (int k = 0; k < px.length; k++) {
                            int c = px[k];
                            gray[k] = (byte) ((((c >> 16) & 0xff) * 77 + ((c >> 8) & 0xff) * 150 + (c & 255) * 29) >> 8);
                        }
                        CamDecoder.Frame f = dec.decode(gray, g.canvasW, g.canvasH);
                        if (f == null) {
                            fail++;
                            lastWhy = dec.why;
                            perFrame.append("  帧 ").append(i + 1).append("/").append(n).append("：✗ ").append(dec.why).append("\n");
                        } else {
                            frames.put(f.idx, f.coded);
                            perFrame.append("  帧 ").append(i + 1).append("/").append(n).append("：✓ idx=").append(f.idx + 1).append("/").append(f.n).append("\n");
                        }
                    }
                    long tDec = System.currentTimeMillis() - t0 - tEnc;
                    FrameCodec.Manifest m = (frames.size() >= n) ? FrameCodec.assemble(frames) : null;
                    boolean shaOk = false;
                    if (m != null) {
                        byte[] h1 = FrameCodec.sha256(m.data), h2 = FrameCodec.sha256(data);
                        shaOk = java.util.Arrays.equals(h1, h2) && java.util.Arrays.equals(m.data, data);
                    }
                    ok = (fail == 0) && m != null && shaOk;
                    out.append(ok ? "✓ 自检通过：" : "✗ 自检未通过：").append(name).append("（").append(data.length).append(" 字节 → 压缩后 ").append(enc.payloadBytes + 12).append(" 字节左右）\n")
                            .append("· 几何：格子 ").append(g.cell).append(" px · 网格 ").append(g.cols).append("×").append(g.rows)
                            .append(" · ").append(n).append(" 帧（每帧 ").append(g.kData).append(" B 有效载荷）\n")
                            .append("· 编码用时 ").append(tEnc).append(" ms · 解码 ").append(n).append(" 帧用时 ").append(tDec).append(" ms（平均 ")
                            .append(n > 0 ? (tDec / n) : 0).append(" ms/帧，仅解码；不含相机/视频取帧）\n")
                            .append("· 解码成功 ").append(n - fail).append("/").append(n).append(" 帧");
                    if (fail > 0) out.append("，最后一次失败原因：").append(lastWhy);
                    out.append("\n");
                    if (m != null) out.append("· 拼装 + SHA-256 比对：").append(shaOk ? "一致 ✓" : "不一致 ✗").append("（").append(m.data.length).append(" 字节）\n");
                    else out.append("· 拼装：帧不全或拼装失败\n");
                    if (g.cell < cellPref) out.append("· 注：").append(cellPref).append(" px 格装不下，已自动改用 ").append(g.cell).append(" px 格\n");
                    if (enc.coded.size() > 1) out.append("· 共 ").append(n).append(" 帧，是多帧文件，自检覆盖了全部帧\n");
                    out.append(perFrame);
                    out.append(ok ? "说明：同一个 App 进程里的“编码 → 渲染 → 解码”全链路是通的；相机拍屏/视频导入还受镜头、对焦、曝光、H.264 压缩影响，本自检不覆盖那些环节。"
                                 : "请把上面失败原因发回；若是“帧头盲同步失败”且用的是 1 px 格，可把格子改为 2/4 px 再自检一次。");
                } catch (Throwable e) {
                    out.append("✗ 自检异常：").append(e);
                }
                final String report = out.toString();
                final boolean pass = ok;
                ui.post(new Runnable() {
                    public void run() {
                        selfTesting = false;
                        if (selfTestBtn != null) selfTestBtn.setEnabled(true);
                        selfTestStatus.setText(report);
                        toast(pass ? "自检通过 ✓" : "自检未通过（详见说明）");
                    }
                });
            }
        }, "self-test").start();
    }

    // ============================================================ 全屏播放
    private void enterImmersive() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 1.0f;
        getWindow().setAttributes(lp);
    }

    private void exitImmersive() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    private void startPlay() {
        if (pendingData == null) {
            toast("先选择文件，或在“文字”页输入内容");
            return;
        }
        if (playing) return;
        playing = true;
        playOverlay.setVisibility(View.VISIBLE);
        mainBox.setVisibility(View.GONE);
        enterImmersive();
        playBadge.setText("正在按屏幕像素准备像素帧…");
        // 等沉浸式把系统栏收掉，窗口尺寸才是整块屏幕的像素
        ui.postDelayed(new Runnable() {
            public void run() {
                if (playing) beginPlayLoop();
            }
        }, 220);
    }

    private void beginPlayLoop() {
        int w = pixelView.getWidth(), h = pixelView.getHeight();
        if (w <= 0 || h <= 0) {                        // 布局还没完成，稍后再试
            ui.postDelayed(new Runnable() {
                public void run() {
                    if (playing) beginPlayLoop();
                }
            }, 120);
            return;
        }
        // PixelView 的像素尺寸就是当前全屏窗口的原生像素（例如 2400×1050）：位图 1:1 铺进去，格子正好是 cell×cell 个设备像素
        FrameCodec.Geom g = geomFor(w, h, cellPref);
        if (g == null) {
            toast("屏幕太小，放不下像素网格");
            stopPlay();
            return;
        }
        if (g.cell != cellPref) {
            toast("当前屏幕方向下 " + cellPref + "px 格放不下，已自动改用 " + g.cell + "px");
        }
        FrameCodec.Encoded enc;
        try {
            enc = FrameCodec.encodeAuto(pendingName, pendingData, w, h, g.cell);   // 装不下会自动降格 + 已含 DEFLATE 压缩
        } catch (Exception e) {
            toast(e.getMessage());
            stopPlay();
            return;
        }
        g = enc.geom;
        if (g.cell != cellPref) {
            toast(cellPref + "px 格装不下这个文件，已自动改用 " + g.cell + " px 格");
        }
        playEnc = enc;
        playIdx = 0;
        pixelView.setGeom(g);
        showFrame(0);
        ui.removeCallbacks(playTick);
        ui.postDelayed(playTick, holdMs);
    }

    private final Runnable playTick = new Runnable() {
        public void run() {
            if (!playing || playEnc == null) return;
            int n = playEnc.coded.size();
            playIdx = (playIdx + 1) % n;
            showFrame(playIdx);
            ui.postDelayed(this, holdMs);
        }
    };

    private void showFrame(int i) {
        int n = playEnc.coded.size();
        FrameCodec.Geom g = playEnc.geom;
        pixelView.show(playEnc.coded.get(i), i, n);
        playBadge.setText("▶ " + playEnc.name + "  ·  帧 " + (i + 1) + "/" + n + "  ·  " + g.cols + "×" + g.rows + " 格 @" + g.cell + "px  ·  " + g.canvasW + "×" + g.canvasH + "  ·  轻触屏幕停止");
    }

    private void stopPlay() {
        if (!playing) return;
        playing = false;
        ui.removeCallbacks(playTick);
        playOverlay.setVisibility(View.GONE);
        mainBox.setVisibility(View.VISIBLE);
        exitImmersive();
        updatePendingInfo();
    }

    // ============================================================ 计算模式（元胞自动机加法器）
    private void startCompute() {
        long a, b;
        try {
            a = Long.parseLong(etA.getText().toString().trim());
            b = Long.parseLong(etB.getText().toString().trim());
        } catch (Exception e) {
            toast("请输入非负整数");
            return;
        }
        long max = (1L << computeBits) - 1;
        if (a < 0 || b < 0 || a > max || b > max) {
            toast(computeBits + " 位模式下每个数要在 0 ~ " + max + " 之间");
            return;
        }
        compA = a;
        compB = b;
        autoLoop = true;
        adderView.load(a, b, computeBits);
        computeStatus.setText("节拍 0 / " + computeBits + "　·　a = " + a + "，b = " + b);
        ui.removeCallbacks(computeRestart);
        ui.removeCallbacks(computeStep);
        ui.postDelayed(computeStep, 300);
    }

    private final Runnable computeRestart = new Runnable() {
        public void run() {
            if (!autoLoop) return;
            adderView.load(compA, compB, computeBits);
            computeStatus.setText("重新开始　·　节拍 0 / " + computeBits);
            ui.postDelayed(computeStep, 400);
        }
    };

    private final Runnable computeStep = new Runnable() {
        public void run() {
            if (!autoLoop) return;
            boolean done = adderView.tick();
            if (!done) {
                computeStatus.setText("节拍 " + adderView.getTick() + " / " + computeBits + "　·　正在处理第 " + adderView.getTick() + " 位（最低位起）");
                ui.postDelayed(this, 280);
            } else {
                long r = adderView.getResult();
                boolean ok = (r == compA + compB);
                computeStatus.setText("✓ 完成：" + compA + " + " + compB + " = " + r
                        + "\n读自像素网格的结果与整数加法" + (ok ? "一致" : "不一致（错误）")
                        + "　·　" + computeBits + " 个节拍 = " + computeBits + " 帧");
                ui.removeCallbacks(computeRestart);
                ui.postDelayed(computeRestart, 2000);
            }
        }
    };

    // ============================================================ 生命周期
    @Override
    protected void onPause() {
        super.onPause();
        if (playing) stopPlay();
    }

    @Override
    public void onBackPressed() {
        if (playing) {
            stopPlay();
        } else {
            super.onBackPressed();
        }
    }
}