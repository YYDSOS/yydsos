package com.minimundo.next.host;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.TextView;

/** 纯代码 UI 的配色与小工具（与 PulseLite 风格对齐）。 */
public final class Ui {

    public static final int BG = 0xFFF3F4F8;
    public static final int CARD = 0xFFFFFFFF;
    public static final int PRIMARY = 0xFF4F46E5;
    public static final int TEXT = 0xFF1C1E27;
    public static final int TEXT_2 = 0xFF8A8F9C;
    public static final int CHIP = 0xFFE8EAF2;

    private Ui() {
    }

    public static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable round(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusDp);
        return d;
    }

    /** 圆角描边背景（次要按钮）。 */
    public static GradientDrawable outline(int color, int strokeColor, int strokeW,
                                            float radiusDp) {
        GradientDrawable d = round(color, radiusDp);
        d.setStroke(strokeW, strokeColor);
        return d;
    }

    /** 文本按钮：圆角纯色底，去掉系统 Button 的默认方框外观。 */
    public static TextView pill(Context ctx, String text, int bg, int textColor,
                                float radiusDp) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(textColor);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setBackground(round(bg, radiusDp));
        t.setClickable(true);
        return t;
    }
}
