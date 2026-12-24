package org.dialoguecutter.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.Nullable;

/** Puts buttons side by side, and on the next line when they do not fit. */
public final class FlowLayout extends ViewGroup {
    private final int gap;

    public FlowLayout(Context context, @Nullable AttributeSet attributes) {
        super(context, attributes);
        gap = Math.round(12 * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            if (v.getVisibility() == GONE) continue;
            v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                    getChildMeasureSpec(heightSpec, 0, v.getLayoutParams().height));
        }
        setMeasuredDimension(width, place(width, false));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        place(r - l, true);
    }

    private int place(int width, boolean layout) {
        boolean mirrored = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        int x = 0;
        int y = 0;
        int line = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            if (v.getVisibility() == GONE) continue;
            int w = v.getMeasuredWidth();
            int h = v.getMeasuredHeight();
            if (x > 0 && x + w > width) {
                x = 0;
                y += line + gap;
                line = 0;
            }
            int left = mirrored ? width - x - w : x;
            if (layout) v.layout(left, y, left + w, y + h);
            x += w + gap;
            line = Math.max(line, h);
        }
        return y + line;
    }
}
