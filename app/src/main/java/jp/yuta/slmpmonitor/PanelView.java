package jp.yuta.slmpmonitor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * 操作画面の描画とタッチ処理。
 * 運転モード：ボタン操作・数値入力・画面切替
 * 編集モード：部品の選択・ドラッグ移動・右下つまみでサイズ変更
 */
public class PanelView extends View {

    public interface Host {
        /** 操作してよければ null、だめなら理由 */
        String canOperate();

        void message(String msg);

        void confirmThen(String msg, Runnable action);

        void requestInput(Panel.Part p);

        void switchScreen(int index);

        /** 操作が行われた（自動ロックのタイマー延長用） */
        void operated();

        /** 編集モードで選択中の部品をタップ */
        void editPart(Panel.Part p);

        void selectionChanged(Panel.Part p);
    }

    private static final int BG_OUTSIDE = 0xFF101316;
    private static final int BG_PANEL = 0xFF1E2329;
    private static final int COLOR_SEL = 0xFF00E5FF;

    private Panel panel;
    private int screenIndex;
    private boolean editMode;
    private boolean fresh = true;
    private boolean showDevice = true;
    private Host host;
    private final DeviceMemory mem = PlcLink.mem;

    /** scale は線の太さ・文字などに使う（縦横の小さい方）。位置は scaleX / scaleY */
    private float scale = 1, scaleX = 1, scaleY = 1, ox, oy;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    // 運転モードのタッチ
    private Panel.Part pressed;
    private boolean pressedInside;
    private Panel.Part momentaryOn;
    private long momentaryOnAt;
    private Runnable pendingRelease;

    // 編集モードのタッチ
    private Panel.Part selected;
    private boolean resizing, moved, wasSelected;
    private float downX, downY;
    private int origX, origY, origW, origH;

    public PanelView(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
        setContentDescription("panel");
    }

    public void setHost(Host h) {
        host = h;
    }

    public void setPanel(Panel p, int screen) {
        panel = p;
        screenIndex = screen;
        selected = null;
        recalc();
        invalidate();
    }

    public void setScreen(int index) {
        releaseMomentary();
        pressed = null;
        screenIndex = index;
        selected = null;
        if (host != null) host.selectionChanged(null);
        invalidate();
    }

    public void setEditMode(boolean e) {
        releaseMomentary();
        pressed = null;
        editMode = e;
        selected = null;
        if (host != null) host.selectionChanged(null);
        invalidate();
    }

    public void setShowDevice(boolean b) {
        showDevice = b;
        invalidate();
    }

    private boolean smallPart(RectF box) {
        return box.height() < 40 * scale || box.width() < 50 * scale;
    }

    /** 小さい部品は左上に番号を置く場所がないので、番号を文字の1行目に入れる */
    private String withDevice(Panel.Part p, String t, RectF box) {
        if (editMode || !showDevice || p.device.isEmpty() || !smallPart(box)) return t;
        return t == null || t.isEmpty() ? p.device : p.device + "\n" + t;
    }

    /** 運転中、ランプ・ボタンの左上にデバイス番号を小さく出す。文字に使える上端を返す */
    private float drawDeviceTag(Canvas c, Panel.Part p, RectF box, int bg) {
        return drawDeviceTag(c, p, box, bg, false);
    }

    private float drawDeviceTag(Canvas c, Panel.Part p, RectF box, int bg, boolean right) {
        if (editMode || !showDevice || p.device.isEmpty()) return box.top;
        // 小さい部品（GOTの小さいランプなど）は番号で名前が隠れるので出さない
        if (smallPart(box)) return box.top;   // 小さい部品は withDevice() で文字に入れる
        float size = Math.max(dp(9), Math.min(11 * scale, box.height() * 0.22f));
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(size);
        text.setTextAlign(Paint.Align.LEFT);
        text.setColor(contrast(bg) == 0xFF000000 ? 0xFF263238 : 0xFFCFD8DC);
        Paint.FontMetrics fm = text.getFontMetrics();
        float pad = Math.max(dp(2), 3 * scale);
        if (right) {
            text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(p.device, box.right - pad, box.top + pad * 0.6f - fm.ascent, text);
            text.setTextAlign(Paint.Align.CENTER);
        } else {
            c.drawText(p.device, box.left + pad, box.top + pad * 0.6f - fm.ascent, text);
        }
        return box.top + (fm.descent - fm.ascent) * 0.8f;
    }

    public void setFresh(boolean f) {
        fresh = f;
    }

    public Panel.Part selected() {
        return selected;
    }

    public void select(Panel.Part p) {
        selected = p;
        if (host != null) host.selectionChanged(p);
        invalidate();
    }

    private Panel.Screen screen() {
        if (panel == null || panel.screens.isEmpty()) return null;
        return panel.screens.get(Math.min(screenIndex, panel.screens.size() - 1));
    }

    // ------------------------------------------------------------ 座標

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        recalc();
    }

    private void recalc() {
        if (panel == null || getWidth() == 0) return;
        float fx = (float) getWidth() / panel.width(), fy = (float) getHeight() / panel.height();
        scale = Math.min(fx, fy);
        if (panel.fill) {
            // 画面いっぱいに伸ばす（縦横の比率は変わる）
            scaleX = fx;
            scaleY = fy;
        } else {
            scaleX = scaleY = scale;
        }
        ox = (getWidth() - panel.width() * scaleX) / 2f;
        oy = (getHeight() - panel.height() * scaleY) / 2f;
    }

    private float vx(float sx) {
        return (sx - ox) / scaleX;
    }

    private float vy(float sy) {
        return (sy - oy) / scaleY;
    }

    private void toScreen(Panel.Part p, RectF out) {
        out.set(ox + p.x * scaleX, oy + p.y * scaleY, ox + (p.x + p.w) * scaleX, oy + (p.y + p.h) * scaleY);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    // ------------------------------------------------------------ 描画

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(BG_OUTSIDE);
        Panel.Screen s = screen();
        if (s == null) return;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(BG_PANEL);
        c.drawRect(ox, oy, ox + panel.width() * scaleX, oy + panel.height() * scaleY, fill);
        Bitmap bg = background(s);
        overlay = bg != null;
        if (bg != null) {
            c.drawBitmap(bg, null, new RectF(ox, oy, ox + panel.width() * scaleX, oy + panel.height() * scaleY), bmpPaint);
        }

        if (editMode) drawGrid(c);
        for (Panel.Part p : s.parts) drawPart(c, p);
        if (editMode) {
            for (Panel.Part p : s.parts) drawEditInfo(c, p);
            if (selected != null && s.parts.contains(selected)) drawSelection(c, selected);
        }
    }

    private void drawGrid(Canvas c) {
        fill.setColor(0x33FFFFFF);
        float stepX = Panel.GRID * 2 * scaleX, stepY = Panel.GRID * 2 * scaleY;
        float rad = Math.max(1f, scale);
        for (float x = ox; x <= ox + panel.width() * scaleX + 0.5f; x += stepX) {
            for (float y = oy; y <= oy + panel.height() * scaleY + 0.5f; y += stepY) {
                c.drawCircle(x, y, rad, fill);
            }
        }
    }

    // ------------------------------------------------------------ 背景画像（GOTの画面など）

    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final java.util.Map<Panel.Screen, Bitmap> bgCache = new java.util.WeakHashMap<>();
    private final java.util.Map<Panel.Screen, String> bgSrc = new java.util.WeakHashMap<>();
    /** 背景画像のある画面：部品は画像の上に重ねて、状態だけを描く */
    private boolean overlay;

    private Bitmap background(Panel.Screen s) {
        if (s.background == null || s.background.isEmpty()) return null;
        if (s.background.equals(bgSrc.get(s))) return bgCache.get(s);
        Bitmap b = null;
        try {
            byte[] raw = android.util.Base64.decode(s.background, android.util.Base64.DEFAULT);
            b = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (IllegalArgumentException ignored) {
        }
        bgCache.put(s, b);
        bgSrc.put(s, s.background);
        return b;
    }

    /** 背景画像の上：デバイス番号を黒い札で左上に出す */
    private void drawChip(Canvas c, Panel.Part p, RectF box) {
        if (editMode || !showDevice || p.device.isEmpty()) return;
        float size = Math.max(dp(8), Math.min(10 * scale, box.height() * 0.45f));
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(size);
        text.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fm = text.getFontMetrics();
        float tw = text.measureText(p.device), th = fm.descent - fm.ascent;
        fill.setColor(0xCC000000);
        c.drawRect(box.left, box.top, Math.min(box.right, box.left + tw + size * 0.4f), box.top + th, fill);
        text.setColor(0xFFFFFFFF);
        c.drawText(p.device, box.left + size * 0.2f, box.top - fm.ascent, text);
    }

    private void drawOverlayPart(Canvas c, Panel.Part p) {
        float rad = Math.min(r.width(), r.height()) * 0.12f;
        boolean stale = !fresh && !editMode;
        switch (p.type) {
            case LAMP: {
                boolean on = p.isOn(mem);
                if (on) {
                    fill.setColor((p.onColor & 0x00FFFFFF) | 0xD0000000);
                    c.drawRoundRect(r, rad * 0.5f, rad * 0.5f, fill);
                    String t = p.onText.isEmpty() ? p.label : p.onText;
                    if (!t.isEmpty() && r.height() >= 24 * scale) drawFitText(c, t, r, contrast(p.onColor), true, 0.42f);
                } else {
                    fill.setColor(0x88000000);   // 消灯：画像を暗くする
                    c.drawRoundRect(r, rad * 0.5f, rad * 0.5f, fill);
                }
                drawChip(c, p, r);
                if (stale) dim(c, rad * 0.5f);
                break;
            }
            case BUTTON:
            case SWITCH: {
                boolean on = p.type == Panel.Type.BUTTON && p.isOn(mem);
                boolean down = (p == pressed && pressedInside) || p == momentaryOn;
                if (on) {
                    fill.setColor((p.onColor & 0x00FFFFFF) | 0x80000000);
                    c.drawRoundRect(r, rad, rad, fill);
                    stroke.setColor(p.onColor);
                    stroke.setStrokeWidth(Math.max(2f, 3 * scale));
                    c.drawRoundRect(r, rad, rad, stroke);
                }
                if (down) {
                    fill.setColor(0x66000000);
                    c.drawRoundRect(r, rad, rad, fill);
                }
                if (p.type == Panel.Type.BUTTON) drawChip(c, p, r);
                break;
            }
            case NUMBER:
            case INPUT: {
                boolean input = p.type == Panel.Type.INPUT;
                boolean down = input && p == pressed && pressedInside;
                fill.setColor(down ? 0xFF2B3440 : 0xFF0C0F12);
                c.drawRect(r, fill);
                if (input) {   // 書き換えできる数値は青い枠
                    stroke.setColor(0xFF64B5F6);
                    stroke.setStrokeWidth(Math.max(1.5f, 2 * scale));
                    c.drawRect(r, stroke);
                }
                String v = p.displayValue(mem) + (p.unit.isEmpty() ? "" : " " + p.unit);
                RectF va = new RectF(r.left + 2, r.top, r.right - 2, r.bottom);
                drawFitTextAligned(c, v, va, stale ? 0xFF78909C : (input ? 0xFFFFFFFF : 0xFF69F0AE), true, 0.8f, Paint.Align.RIGHT);
                drawChip(c, p, r);
                break;
            }
            case TEXT:
            default:
                drawFitText(c, p.label, r, p.textColor, true, 0.7f);
        }
    }

    private void drawPart(Canvas c, Panel.Part p) {
        toScreen(p, r);
        if (overlay && !editMode && !p.own) {
            drawOverlayPart(c, p);
            return;
        }
        float rad = Math.min(r.width(), r.height()) * 0.12f;
        boolean stale = !fresh && !editMode;
        switch (p.type) {
            case LAMP: {
                // ランプは「表示窓」：影なし・角を小さく・点灯色の枠。消灯は黒っぽい窓（ボタンと見分けやすく）
                boolean on = p.isOn(mem);
                float lr = rad * 0.5f;
                int col;
                stroke.setStrokeWidth(Math.max(2f, 2 * scale));
                RectF in = new RectF(r);
                in.inset(stroke.getStrokeWidth() / 2, stroke.getStrokeWidth() / 2);
                int tcol;
                if (on) {
                    col = p.onColor;
                    fill.setColor(col);
                    c.drawRoundRect(r, lr, lr, fill);
                    stroke.setColor(mix(col, 0xFFFFFFFF, 0.45f));
                    c.drawRoundRect(in, lr, lr, stroke);
                    RectF in2 = new RectF(r);
                    in2.inset(4 * scale, 4 * scale);
                    stroke.setStrokeWidth(Math.max(1f, scale));
                    stroke.setColor(mix(col, 0xFFFFFFFF, 0.3f));
                    c.drawRoundRect(in2, lr, lr, stroke);
                    tcol = contrast(col);
                } else {
                    col = p.offColor == 0xFF37474F ? 0xFF15191D : p.offColor;
                    fill.setColor(col);
                    c.drawRoundRect(r, lr, lr, fill);
                    stroke.setColor(mix(p.onColor, col, 0.45f));
                    c.drawRoundRect(in, lr, lr, stroke);
                    tcol = col == 0xFF15191D ? 0xFF90A4AE : contrast(col);
                }
                String t = on ? (p.onText.isEmpty() ? p.label : p.onText) : (p.offText.isEmpty() ? p.label : p.offText);
                RectF lb = new RectF(r);
                lb.top = drawDeviceTag(c, p, r, col);
                drawFitText(c, withDevice(p, t, r), lb, tcol, true, 0.42f);
                if (stale) dim(c, lr);
                break;
            }
            case BUTTON:
            case SWITCH: {
                boolean on = p.type == Panel.Type.BUTTON ? p.isOn(mem) : false;
                boolean down = (p == pressed && pressedInside) || p == momentaryOn;
                int base = on ? p.onColor : p.offColor;
                // 影（押していないときだけ）
                float depth = down ? 0 : 4 * scale;
                if (depth > 0) {
                    fill.setColor(0xFF0B0D10);
                    RectF sh = new RectF(r);
                    sh.offset(0, depth);
                    c.drawRoundRect(sh, rad, rad, fill);
                }
                RectF b = new RectF(r);
                if (down) b.offset(0, 3 * scale);
                fill.setColor(down ? darker(base) : base);
                c.drawRoundRect(b, rad, rad, fill);
                stroke.setColor(0x55FFFFFF);
                stroke.setStrokeWidth(Math.max(1.5f, 1.5f * scale));
                c.drawRoundRect(b, rad, rad, stroke);
                String t = p.label;
                if (p.type == Panel.Type.BUTTON) {
                    if (on && !p.onText.isEmpty()) t = p.onText;
                    if (!on && !p.offText.isEmpty()) t = p.offText;
                } else {
                    t = "▶ " + t;
                }
                RectF lb = new RectF(b);
                if (p.type == Panel.Type.BUTTON) lb.top = drawDeviceTag(c, p, b, down ? darker(base) : base);
                if (p.type == Panel.Type.BUTTON) t = withDevice(p, t, b);
                drawFitText(c, t, lb, contrast(down ? darker(base) : base), true, 0.38f);
                break;
            }
            case NUMBER:
            case INPUT: {
                boolean input = p.type == Panel.Type.INPUT;
                boolean down = input && p == pressed && pressedInside;
                fill.setColor(down ? 0xFF2B3440 : 0xFF0C0F12);
                c.drawRoundRect(r, rad * 0.6f, rad * 0.6f, fill);
                stroke.setColor(input ? 0xFF64B5F6 : 0xFF455A64);
                stroke.setStrokeWidth(Math.max(1.5f, (input ? 2.5f : 1.5f) * scale));
                c.drawRoundRect(r, rad * 0.6f, rad * 0.6f, stroke);

                float pad = Math.min(r.height(), r.width()) * 0.1f;
                boolean showLabel = !p.label.isEmpty() && p.h >= 50;
                RectF valueArea = new RectF(r.left + pad, r.top, r.right - pad, r.bottom);
                if (showLabel) {
                    RectF la = new RectF(r.left + pad, r.top + pad * 0.5f, r.right - pad, r.top + r.height() * 0.36f);
                    text.setTextAlign(Paint.Align.LEFT);
                    drawFitTextAligned(c, p.label + (input ? "  ✎" : ""), la, 0xFFB0BEC5, false, 0.9f, Paint.Align.LEFT);
                    valueArea.top = la.bottom;
                }
                if (showLabel) drawDeviceTag(c, p, r, 0xFF0C0F12, true);
                else valueArea.top = drawDeviceTag(c, p, r, 0xFF0C0F12);
                String v = p.displayValue(mem);
                String unit = p.unit.isEmpty() ? "" : " " + p.unit;
                int vc = stale ? 0xFF78909C : (input ? 0xFFFFFFFF : 0xFF69F0AE);
                drawFitTextAligned(c, v + unit, valueArea, vc, true, showLabel ? 0.8f : 0.6f, Paint.Align.RIGHT);
                break;
            }
            case TEXT:
            default:
                drawFitText(c, p.label, r, p.textColor, true, 0.7f);
        }
    }

    private void dim(Canvas c, float rad) {
        fill.setColor(0x99202428);
        c.drawRoundRect(r, rad, rad, fill);
    }

    private void drawEditInfo(Canvas c, Panel.Part p) {
        toScreen(p, r);
        stroke.setColor(0x55FFFFFF);
        stroke.setStrokeWidth(1);
        c.drawRect(r, stroke);
        String info = p.deviceSummary();
        if (info.isEmpty()) return;
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(dp(10));
        text.setTextAlign(Paint.Align.LEFT);
        float tw = text.measureText(info);
        fill.setColor(0xCC000000);
        c.drawRect(r.left, r.bottom - dp(13), r.left + tw + dp(6), r.bottom, fill);
        text.setColor(0xFFFFEB3B);
        c.drawText(info, r.left + dp(3), r.bottom - dp(3), text);
    }

    private void drawSelection(Canvas c, Panel.Part p) {
        toScreen(p, r);
        stroke.setColor(COLOR_SEL);
        stroke.setStrokeWidth(dp(2));
        c.drawRect(r, stroke);
        float hs = handleSize();
        fill.setColor(COLOR_SEL);
        c.drawRect(r.right - hs, r.bottom - hs, r.right, r.bottom, fill);
        stroke.setColor(0xFF000000);
        stroke.setStrokeWidth(dp(1.5f));
        // つまみの斜線
        c.drawLine(r.right - hs * 0.75f, r.bottom - hs * 0.2f, r.right - hs * 0.2f, r.bottom - hs * 0.75f, stroke);
        c.drawLine(r.right - hs * 0.45f, r.bottom - hs * 0.2f, r.right - hs * 0.2f, r.bottom - hs * 0.45f, stroke);
    }

    private float handleSize() {
        return dp(22);
    }

    private void drawFitText(Canvas c, String s, RectF box, int color, boolean bold, float maxFrac) {
        drawFitTextAligned(c, s, box, color, bold, maxFrac, Paint.Align.CENTER);
    }

    /** 枠に収まる大きさで文字を描く（改行対応） */
    private void drawFitTextAligned(Canvas c, String s, RectF box, int color, boolean bold, float maxFrac, Paint.Align align) {
        if (s == null || s.isEmpty()) return;
        String[] lines = s.split("\n");
        text.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        text.setTextAlign(align);
        float pad = Math.min(box.width(), box.height()) * 0.08f;
        float availW = box.width() - pad * 2;
        float availH = box.height() - pad * 2;
        float size = Math.min(availH * maxFrac, availH / lines.length * 0.85f);
        size = Math.max(size, 6);
        text.setTextSize(size);
        float widest = 0;
        for (String l : lines) widest = Math.max(widest, text.measureText(l));
        if (widest > availW && widest > 0) {
            size = Math.max(6, size * availW / widest);
            text.setTextSize(size);
        }
        text.setColor(color);
        Paint.FontMetrics fm = text.getFontMetrics();
        float lineH = fm.descent - fm.ascent;
        float total = lineH * lines.length;
        float y = box.centerY() - total / 2f - fm.ascent;
        float x = align == Paint.Align.LEFT ? box.left + pad : align == Paint.Align.RIGHT ? box.right - pad : box.centerX();
        for (String l : lines) {
            c.drawText(l, x, y, text);
            y += lineH;
        }
    }

    private static int mix(int a, int b, float t) {
        int out = 0xFF000000;
        for (int sh = 16; sh >= 0; sh -= 8) {
            int ca = (a >> sh) & 0xFF, cb = (b >> sh) & 0xFF;
            out |= ((int) (ca + (cb - ca) * t)) << sh;
        }
        return out;
    }

    private static int contrast(int bg) {
        int rr = (bg >> 16) & 0xFF, gg = (bg >> 8) & 0xFF, bb = bg & 0xFF;
        double lum = 0.299 * rr + 0.587 * gg + 0.114 * bb;
        return lum > 160 ? 0xFF000000 : 0xFFFFFFFF;
    }

    private static int darker(int c) {
        int rr = (int) (((c >> 16) & 0xFF) * 0.7), gg = (int) (((c >> 8) & 0xFF) * 0.7), bb = (int) ((c & 0xFF) * 0.7);
        return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
    }

    // ------------------------------------------------------------ タッチ

    private Panel.Part hit(float vx, float vy) {
        Panel.Screen s = screen();
        if (s == null) return null;
        for (int i = s.parts.size() - 1; i >= 0; i--) {
            Panel.Part p = s.parts.get(i);
            if (p.contains(vx, vy)) return p;
        }
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (panel == null || host == null) return false;
        return editMode ? touchEdit(e) : touchRun(e);
    }

    private boolean touchRun(MotionEvent e) {
        float vx = vx(e.getX()), vy = vy(e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                Panel.Part p = hit(vx, vy);
                if (p == null || p.type == Panel.Type.LAMP || p.type == Panel.Type.NUMBER || p.type == Panel.Type.TEXT) {
                    pressed = null;
                    return true;
                }
                if (p.operable()) {
                    String why = host.canOperate();
                    if (why != null) {
                        host.message(why);
                        pressed = null;
                        return true;
                    }
                }
                pressed = p;
                pressedInside = true;
                if (p.type == Panel.Type.BUTTON && p.action == Panel.Action.MOMENTARY) {
                    if (p.holdMs > 0) {
                        // 押し続け（ON遅延）：決めた時間押し続けたらON。途中で離せば何もしない
                        final Panel.Part hp = p;
                        pendingHold = () -> {
                            pendingHold = null;
                            if (pressed == hp && pressedInside) pressMomentary(hp);
                            invalidate();
                        };
                        postDelayed(pendingHold, p.holdMs);
                        host.message("押し続けてください（" + (p.holdMs / 1000.0) + "秒）");
                    } else {
                        pressMomentary(p);
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (pressed != null) {
                    boolean in = pressed.contains(vx, vy);
                    if (in != pressedInside) {
                        pressedInside = in;
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP: {
                Panel.Part p = pressed;
                boolean inside = p != null && p.contains(vx, vy);
                pressed = null;
                if (p != null) {
                    if (p.type == Panel.Type.BUTTON && p.action == Panel.Action.MOMENTARY) {
                        cancelHold();
                        releaseMomentaryLater();
                    } else if (inside) {
                        tapped(p);
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = null;
                cancelHold();
                releaseMomentaryLater();
                invalidate();
                return true;
            default:
                return true;
        }
    }

    private void tapped(final Panel.Part p) {
        switch (p.type) {
            case SWITCH:
                host.switchScreen(p.target);
                return;
            case INPUT:
                host.requestInput(p);
                return;
            case BUTTON: {
                final Runnable act = () -> {
                    String why = host.canOperate();
                    if (why != null) {
                        host.message(why);
                        return;
                    }
                    try {
                        switch (p.action) {
                            case ALTERNATE:
                                p.writeBit(mem, !p.readBit(mem));
                                break;
                            case SET:
                                p.writeBit(mem, true);
                                break;
                            case RESET:
                                p.writeBit(mem, false);
                                break;
                            case WORD_SET:
                                p.writeNumber(mem, p.setValue);
                                break;
                            default:
                        }
                        p.runMore(mem, true);
                        host.operated();
                    } catch (RuntimeException ex) {
                        host.message("設定エラー: " + ex.getMessage());
                    }
                    invalidate();
                };
                if (p.confirm) {
                    String what = p.action == Panel.Action.WORD_SET ? p.device + " に " + p.setValue + " を書込みます"
                            : p.action == Panel.Action.ALTERNATE ? p.device + " を切り替えます"
                            : p.device + " を " + (p.action == Panel.Action.SET ? "ON" : "OFF") + " にします";
                    host.confirmThen("「" + p.label + "」\n" + what, act);
                } else {
                    act.run();
                }
                return;
            }
            default:
        }
    }

    private Runnable pendingHold;

    private void cancelHold() {
        if (pendingHold != null) {
            removeCallbacks(pendingHold);
            pendingHold = null;
        }
    }

    private void pressMomentary(Panel.Part p) {
        if (pendingRelease != null) {
            removeCallbacks(pendingRelease);
            pendingRelease.run();
        }
        try {
            p.writeBitTemp(mem, true);
            p.runMore(mem, true);
            momentaryOn = p;
            momentaryOnAt = System.currentTimeMillis();
            host.operated();
        } catch (RuntimeException ex) {
            host.message("設定エラー: " + ex.getMessage());
        }
    }

    /** 最小ON時間を守ってからOFF（PLCの読出し周期より短い押下を取りこぼさないため） */
    private void releaseMomentaryLater() {
        final Panel.Part p = momentaryOn;
        if (p == null) return;
        long remain = p.minOnMs - (System.currentTimeMillis() - momentaryOnAt);
        pendingRelease = () -> {
            pendingRelease = null;
            try {
                p.writeBitTemp(mem, false);
                p.runMore(mem, false);
            } catch (RuntimeException ignored) {
            }
            if (momentaryOn == p) momentaryOn = null;
            invalidate();
        };
        if (remain > 0) postDelayed(pendingRelease, remain);
        else pendingRelease.run();
    }

    /** 画面を離れるときなど、押しっぱなしのモーメンタリを即OFF */
    public void releaseMomentary() {
        cancelHold();
        if (pendingRelease != null) {
            removeCallbacks(pendingRelease);
            pendingRelease.run();
        }
        if (momentaryOn != null) {
            try {
                momentaryOn.writeBitTemp(mem, false);
                momentaryOn.runMore(mem, false);
            } catch (RuntimeException ignored) {
            }
            momentaryOn = null;
        }
        pressed = null;
        invalidate();
    }

    private boolean touchEdit(MotionEvent e) {
        float vx = vx(e.getX()), vy = vy(e.getY());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                moved = false;
                resizing = false;
                downX = e.getX();
                downY = e.getY();
                if (selected != null) {
                    toScreen(selected, r);
                    float hs = handleSize() * 1.4f;   // つまみは少し広めに判定
                    if (e.getX() >= r.right - hs && e.getX() <= r.right + hs * 0.3f
                            && e.getY() >= r.bottom - hs && e.getY() <= r.bottom + hs * 0.3f) {
                        resizing = true;
                        wasSelected = true;
                        remember(selected);
                        return true;
                    }
                }
                Panel.Part p = hit(vx, vy);
                wasSelected = p != null && p == selected;
                if (p != selected) select(p);
                if (p != null) remember(p);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (selected == null) return true;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!moved && Math.hypot(dx, dy) < dp(6)) return true;
                moved = true;
                selected.own = true;   // 動かした部品は背景の絵とずれるので自分で描く
                float vdx = dx / scaleX, vdy = dy / scaleY;
                if (resizing) {
                    selected.w = Math.max(Panel.GRID * 2, Panel.snap(origW + vdx));
                    selected.h = Math.max(Panel.GRID * 2, Panel.snap(origH + vdy));
                    selected.w = Math.min(selected.w, panel.width() - selected.x);
                    selected.h = Math.min(selected.h, panel.height() - selected.y);
                } else {
                    selected.x = Panel.snap(origX + vdx);
                    selected.y = Panel.snap(origY + vdy);
                    panel.clamp(selected);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (selected != null && !moved && wasSelected && !resizing) {
                    host.editPart(selected);
                }
                if (moved) host.selectionChanged(selected);
                return true;
            default:
                return true;
        }
    }

    private void remember(Panel.Part p) {
        origX = p.x;
        origY = p.y;
        origW = p.w;
        origH = p.h;
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseMomentary();
        super.onDetachedFromWindow();
    }
}
