package io.github.hhaouala.videosegmenter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class TimelineView extends View {
    record Item(int id, int order, long start, long end, int color) {}
    record Placed(Item item, int lane) {}

    interface Listener {
        void seek(long at);
        void select(int id);
        void adjust(boolean start, long at);
        void create(long start, long end);
        void released();
    }

    private static final int ACCENT = 0xffffb84f;
    private static final int SUBTLE = 0xff9faec2;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArrayList<Placed> layout = new ArrayList<>();
    private final float scale;
    private Listener listener;
    private long duration;
    private long cursor;
    private long anchor;
    private long draggingAt;
    private float downX;
    private int active;
    private int target;
    private int lanes = 1;
    private boolean startHandle;
    private boolean endHandle;
    private boolean dragged;

    TimelineView(Context context) {
        super(context);
        scale = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setListener(Listener value) { listener = value; }

    void show(List<Item> items, int active, long duration) {
        this.active = active;
        this.duration = duration;
        layout.clear();
        ArrayList<Item> ordered = new ArrayList<>(items);
        ordered.sort(Comparator.comparingLong(Item::start));
        ArrayList<Long> ends = new ArrayList<>();
        for (Item item : ordered) {
            int lane = 0;
            while (lane < ends.size() && ends.get(lane) > item.start) lane++;
            if (lane == ends.size()) ends.add(item.end);
            else ends.set(lane, item.end);
            layout.add(new Placed(item, lane));
        }
        int count = Math.max(1, ends.size());
        if (lanes != count) { lanes = count; requestLayout(); }
        invalidate();
    }

    void setCursor(long position) { cursor = position; invalidate(); }

    private float dp(float value) { return value * scale; }
    private float left() { return dp(8); }
    private float right() { return Math.max(left() + 1, getWidth() - dp(8)); }
    private float x(long time) { return left() + (duration == 0 ? 0 : (right() - left()) * time / duration); }
    private float y(int lane) { return dp(25 + 32 * lane); }
    private long time(float x) { return Math.round(duration * Math.max(0f, Math.min(1f, (x - left()) / (right() - left())))); }

    @Override protected void onMeasure(int width, int height) {
        setMeasuredDimension(MeasureSpec.getSize(width), (int) dp(31 + lanes * 32));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float bottom = getHeight() - dp(5);
        paint.setColor(0xff101722);
        canvas.drawRoundRect(left(), dp(20), right(), bottom, dp(5), dp(5), paint);
        paint.setTextSize(dp(10));
        paint.setTypeface(Typeface.MONOSPACE);
        for (int tick = 0; tick <= 4; tick++) {
            float tickX = left() + (right() - left()) * tick / 4;
            long time = duration * tick / 4;
            String value = duration == 0 ? "—" : MainActivity.format(time);
            if (value.length() == 12 && time < 3600000) value = value.substring(3, duration < 6000 ? 12 : 8);
            paint.setColor(0xff2a3545);
            canvas.drawLine(tickX, dp(17), tickX, bottom, paint);
            paint.setColor(SUBTLE);
            float align = tick == 0 ? 0 : tick == 4 ? paint.measureText(value) : paint.measureText(value) / 2;
            canvas.drawText(value, tickX - align, dp(12), paint);
        }
        for (Placed placement : layout) drawClip(canvas, placement);
        if (dragged && target == 0 && !startHandle && !endHandle) {
            paint.setColor(0x66ffb84f);
            canvas.drawRoundRect(x(Math.min(anchor, draggingAt)), y(0), x(Math.max(anchor, draggingAt)),
                    y(0) + dp(25), dp(4), dp(4), paint);
        }
        if (duration > 0) {
            paint.setColor(ACCENT);
            float playhead = x(cursor);
            canvas.drawRect(playhead - dp(1), dp(16), playhead + dp(1), bottom, paint);
            canvas.drawCircle(playhead, dp(18), dp(3), paint);
        }
    }

    private void drawClip(Canvas canvas, Placed placement) {
        Item clip = placement.item;
        float start = x(clip.start);
        float end = Math.max(start + dp(3), x(clip.end));
        float top = y(placement.lane);
        float bottom = top + dp(25);
        RectF frame = new RectF(start, top, end, bottom);
        paint.setColor((clip.color & 0x00ffffff) | 0x68000000);
        canvas.drawRoundRect(frame, dp(4), dp(4), paint);
        paint.setColor(clip.id == active ? ACCENT : clip.color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(clip.id == active ? 2 : 1));
        canvas.drawRoundRect(frame, dp(4), dp(4), paint);
        paint.setStyle(Paint.Style.FILL);
        if (clip.id == active) {
            float handle = Math.min(dp(9), (end - start) / 2);
            paint.setColor(clip.color);
            canvas.drawRect(start, top, start + handle, bottom, paint);
            canvas.drawRect(end - handle, top, end, bottom, paint);
        }
        if (end - start >= dp(21)) {
            paint.setColor(Color.WHITE);
            paint.setTextSize(dp(11));
            String label = Integer.toString(clip.order);
            canvas.drawText(label, (start + end - paint.measureText(label)) / 2, top + dp(16), paint);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (duration <= 0 || listener == null) return false;
        float px = event.getX();
        float py = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = px;
                target = 0;
                startHandle = endHandle = dragged = false;
                anchor = draggingAt = time(px);
                if (py >= dp(20)) {
                    for (Placed placement : layout) {
                        Item item = placement.item;
                        if (py < y(placement.lane) - dp(4) || py > y(placement.lane) + dp(29)) continue;
                        float start = x(item.start), end = x(item.end);
                        if (item.id == active && (Math.abs(px - start) <= dp(14) || Math.abs(px - end) <= dp(14))) {
                            target = item.id;
                            startHandle = Math.abs(px - start) <= Math.abs(px - end);
                            endHandle = !startHandle;
                            break;
                        }
                        if (px >= start && px <= Math.max(start + dp(4), end)) target = item.id;
                    }
                }
                if (py < dp(20)) target = -1;
                getParent().requestDisallowInterceptTouchEvent(true);
                if (target <= 0) listener.seek(anchor);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragged && Math.abs(px - downX) >= dp(4)) dragged = true;
                draggingAt = time(px);
                if (dragged && (startHandle || endHandle)) listener.adjust(startHandle, draggingAt);
                else if (target <= 0) listener.seek(draggingAt);
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (startHandle || endHandle) {
                    if (dragged) listener.adjust(startHandle, time(px));
                } else if (target > 0) {
                    listener.select(target);
                } else if (target == 0 && dragged && anchor != time(px)) {
                    listener.create(Math.min(anchor, time(px)), Math.max(anchor, time(px)));
                }
                performClick();
                finishGesture();
                return true;
            case MotionEvent.ACTION_CANCEL:
                finishGesture();
                return true;
            default:
                return true;
        }
    }

    private void finishGesture() {
        dragged = false;
        getParent().requestDisallowInterceptTouchEvent(false);
        listener.released();
        invalidate();
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }
}
