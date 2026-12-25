package org.dialoguecutter.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import androidx.annotation.Nullable;
import java.util.Locale;
import org.dialoguecutter.R;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;

/**
 * The whole movie laid out in rows of film, like strips on an editing bench. What is kept is film,
 * with a pencil mark wherever someone speaks. What is taken out is simply not there.
 */
public final class FilmView extends View {
    public interface OnTouchTimeListener {
        /** @param timeUs a time in the source movie */
        void onTouchTime(long timeUs);
    }

    private static final int[] ROW_MINUTES = {1, 2, 3, 5, 10, 15, 20, 30, 60, 120, 240};
    private static final long MINUTE_US = 60_000_000;
    private static final long BLANK_US = 95 * MINUTE_US;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holes = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thread = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path pointer = new Path();
    private final float dp;
    private final float gutter;
    private final float textHeight;
    private final int film;
    private final int filmWaiting;
    private final int pencil;
    private final int pencilWaiting;
    private final int playhead;
    private final int touchSlop;

    @Nullable private CutPlan plan;
    private long durationUs;
    private long[] talk = new long[0];
    private long doneUs = -1;
    private long touchedUs = -1;
    private long rowUs = 10 * MINUTE_US;
    private int rows;
    private float pitch;
    private float[] holePoints = new float[256];
    @Nullable private OnTouchTimeListener listener;
    private float downX;

    public FilmView(Context context, @Nullable AttributeSet attributes) {
        super(context, attributes);
        dp = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        film = context.getColor(R.color.film);
        filmWaiting = context.getColor(R.color.film_waiting);
        pencil = context.getColor(R.color.pencil);
        pencilWaiting = context.getColor(R.color.pencil_waiting);
        playhead = context.getColor(R.color.playhead);
        holes.setColor(context.getColor(R.color.film_hole));
        holes.setStrokeCap(Paint.Cap.SQUARE);
        thread.setColor(context.getColor(R.color.line));
        text.setColor(context.getColor(R.color.ink_soft));
        text.setTextSize(13 * getResources().getDisplayMetrics().scaledDensity);
        text.setTypeface(Typeface.create(getResources().getFont(R.font.barlow), Typeface.NORMAL));
        text.setFontFeatureSettings("tnum");
        gutter = text.measureText("0:00") + 12 * dp;
        textHeight = -text.ascent();
    }

    public void setOnTouchTimeListener(@Nullable OnTouchTimeListener l) {
        listener = l;
    }

    /**
     * Shows a movie.
     *
     * @param talk start and end times of all stretches with dialogue, in turn and in order
     */
    public void show(CutPlan plan, long[] talk) {
        boolean resized = plan.sourceUs != durationUs;
        this.plan = plan;
        this.talk = talk;
        durationUs = plan.sourceUs;
        if (resized) {
            touchedUs = -1;
            requestLayout();
        }
        invalidate();
    }

    /** Shows film with nothing on it, before there is a movie. */
    public void showBlank() {
        if (plan == null && durationUs == BLANK_US) return;
        plan = null;
        talk = new long[0];
        doneUs = -1;
        touchedUs = -1;
        durationUs = BLANK_US;
        requestLayout();
        invalidate();
    }

    /** Shows how far an export has come, from 0 to 1, or -1 when none is running. */
    public void showProgress(double fraction) {
        long done = fraction < 0 || plan == null ? -1
                : plan.toSourceUs((long) (plan.outputUs() * Math.min(1, fraction)));
        if (done == doneUs) return;
        doneUs = done;
        invalidate();
    }

    public void clearTouch() {
        touchedUs = -1;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height;
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) {
            height = MeasureSpec.getSize(heightSpec);
            layOutRows(plan == null ? 5 : height / (40 * dp));
            pitch = Math.min(76 * dp, height / (float) Math.max(1, rows));
        } else {
            layOutRows(plan == null ? 5 : width > 640 * dp ? 6 : 8);
            pitch = 44 * dp;
            height = Math.round(rows * pitch);
        }
        setMeasuredDimension(width, height);
    }

    private void layOutRows(float most) {
        for (int minutes : ROW_MINUTES) {
            rowUs = minutes * MINUTE_US;
            rows = (int) ((durationUs + rowUs - 1) / rowUs);
            if (rows <= most) return;
        }
    }

    /** Room for the times on the left, which blank film does not have. */
    private float left() {
        return plan == null ? 0 : gutter;
    }

    private float x(long timeUs, int row) {
        float gutter = left();
        return gutter + (timeUs - row * rowUs) / (float) rowUs * (getWidth() - gutter);
    }

    private float top(int row) {
        return row * pitch;
    }

    private float filmHeight() {
        return pitch - 12 * dp;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (plan == null) {
            for (int row = 0; row < rows; row++) {
                long from = row * rowUs;
                long to = Math.min(durationUs, from + rowUs);
                drawFilm(canvas, row, from, to, top(row), top(row) + filmHeight(), false);
            }
            return;
        }
        for (int row = 0; row < rows; row++) drawRow(canvas, row);
        if (doneUs >= 0 && doneUs < durationUs) drawPlayhead(canvas, doneUs);
        if (touchedUs >= 0) drawPlayhead(canvas, touchedUs);
    }

    private void drawRow(Canvas canvas, int row) {
        long from = row * rowUs;
        long to = Math.min(durationUs, from + rowUs);
        float top = top(row);
        float bottom = top + filmHeight();
        float middle = (top + bottom) / 2;
        long minutes = from / MINUTE_US;
        canvas.drawText(String.format(Locale.ENGLISH, "%d:%02d", minutes / 60, minutes % 60),
                0, middle + textHeight * 0.36f, text);
        thread.setStrokeWidth(dp);
        canvas.drawLine(gutter, middle, x(to, row), middle, thread);

        for (int i = Math.max(0, plan.indexAt(from)); i < plan.kept.size(); i++) {
            Span s = plan.kept.get(i);
            if (s.startUs >= to) break;
            if (s.endUs <= from) continue;
            long start = Math.max(from, s.startUs);
            long end = Math.min(to, s.endUs);
            if (doneUs > start && doneUs < end) {
                drawFilm(canvas, row, start, doneUs, top, bottom, true);
                drawFilm(canvas, row, doneUs, end, top, bottom, false);
            } else {
                // Without subtitles nothing is decided yet, and the film stays pale.
                boolean finished = doneUs < 0 ? talk.length > 0 : end <= doneUs;
                drawFilm(canvas, row, start, end, top, bottom, finished);
            }
        }
    }

    private void drawFilm(Canvas canvas, int row, long from, long to, float top, float bottom,
            boolean finished) {
        float left = x(from, row);
        // Every kept scene stays visible, however short.
        float right = Math.max(x(to, row), left + 1.5f * dp);
        fill.setColor(finished ? film : filmWaiting);
        canvas.drawRect(left, top, right, bottom, fill);

        // The holes keep their place on the film while the cuts move over it.
        float hole = 3 * dp;
        float every = 9 * dp;
        float inset = 4 * dp;
        int n = 0;
        for (float at = (float) Math.ceil((left - left() + hole) / every) * every + left();
                at < right - hole; at += every) {
            if (n + 4 > holePoints.length) holePoints = java.util.Arrays.copyOf(holePoints, n * 2);
            holePoints[n++] = at;
            holePoints[n++] = top + inset;
            holePoints[n++] = at;
            holePoints[n++] = bottom - inset;
        }
        holes.setStrokeWidth(hole);
        canvas.drawPoints(holePoints, 0, n, holes);

        fill.setColor(finished ? pencil : pencilWaiting);
        float markTop = top + 9 * dp;
        float markBottom = bottom - 9 * dp;
        for (int i = firstTalkAfter(from); i < talk.length && talk[i] < to; i += 2) {
            float a = x(Math.max(from, talk[i]), row);
            float b = x(Math.min(to, talk[i + 1]), row);
            canvas.drawRect(a, markTop, Math.max(b, a + dp), markBottom, fill);
        }
    }

    /** Index of the first stretch of dialogue that ends after {@code timeUs}. */
    private int firstTalkAfter(long timeUs) {
        int low = 0;
        int high = talk.length / 2;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (talk[mid * 2 + 1] > timeUs) high = mid; else low = mid + 1;
        }
        return low * 2;
    }

    private void drawPlayhead(Canvas canvas, long timeUs) {
        int row = (int) Math.min(rows - 1, timeUs / rowUs);
        float x = x(timeUs, row);
        float top = top(row);
        fill.setColor(playhead);
        canvas.drawRect(x - dp, top - 2 * dp, x + dp, top + filmHeight() + 4 * dp, fill);
        pointer.rewind();
        pointer.moveTo(x - 5 * dp, top + filmHeight() + 9 * dp);
        pointer.lineTo(x + 5 * dp, top + filmHeight() + 9 * dp);
        pointer.lineTo(x, top + filmHeight() + 2 * dp);
        pointer.close();
        canvas.drawPath(pointer, fill);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (plan == null || listener == null || rows == 0) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = e.getX();
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                // Moving along the film reads it; moving across it scrolls the page.
                if (Math.abs(e.getX() - downX) > touchSlop) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    touch(e);
                }
                return true;
            }
            case MotionEvent.ACTION_UP -> {
                touch(e);
                performClick();
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void touch(MotionEvent e) {
        int row = Math.max(0, Math.min(rows - 1, (int) (e.getY() / pitch)));
        float along = (e.getX() - gutter) / (getWidth() - gutter);
        long time = row * rowUs + (long) (Math.max(0, Math.min(1, along)) * rowUs);
        touchedUs = Math.max(0, Math.min(durationUs - 1, time));
        invalidate();
        listener.onTouchTime(touchedUs);
    }
}
