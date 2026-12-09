package dev.obdgarage.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** A simple line graph of the last few readings of one value. */
final class GraphView extends View {
    static final int CAPACITY = 150;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axis = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final List<Double> data = new ArrayList<>();
    private String heading = "";
    private final float density;

    GraphView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        line.setColor(Color.parseColor("#1565c0"));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2 * density);
        axis.setColor(Color.parseColor("#c8ccd2"));
        text.setColor(Color.parseColor("#666666"));
        text.setTextSize(11 * density);
        text.setTextAlign(Paint.Align.RIGHT);
        title.setColor(Color.parseColor("#333333"));
        title.setTextSize(14 * density);
        title.setFakeBoldText(true);
        setBackgroundColor(Color.WHITE);
    }

    void setSeries(String heading, Collection<Double> values) {
        this.heading = heading;
        data.clear();
        data.addAll(values);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        canvas.drawText(heading, 10 * density, 22 * density, title);
        if (data.size() < 2) {
            return;
        }
        float left = 46 * density;
        float right = 10 * density;
        float top = 34 * density;
        float bottom = 12 * density;
        double low = Double.MAX_VALUE;
        double high = -Double.MAX_VALUE;
        for (double v : data) {
            low = Math.min(low, v);
            high = Math.max(high, v);
        }
        if (high - low < 1e-9) {
            low -= 1;
            high += 1;
        }
        canvas.drawLine(left, top, left, h - bottom, axis);
        canvas.drawLine(left, h - bottom, w - right, h - bottom, axis);
        canvas.drawText(dev.obdgarage.engine.Pids.format(high), left - 6 * density, top + 4 * density, text);
        canvas.drawText(dev.obdgarage.engine.Pids.format(low), left - 6 * density, h - bottom, text);
        path.reset();
        for (int i = 0; i < data.size(); i++) {
            float x = left + (w - left - right) * i / (CAPACITY - 1);
            float y = (float) (h - bottom - (h - top - bottom) * (data.get(i) - low) / (high - low));
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        canvas.drawPath(path, line);
    }
}
