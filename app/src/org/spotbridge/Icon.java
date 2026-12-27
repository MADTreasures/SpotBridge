package org.spotbridge;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * The few icons the app needs, drawn as vectors on a 24x24 grid. Old Android fonts lack
 * the media symbols, and this keeps the APK free of bitmap assets.
 */
final class Icon extends Drawable {
    static final int PLAY = 0, PAUSE = 1, NEXT = 2, PREV = 3, SHUFFLE = 4, SEARCH = 5, BACK = 6,
            MENU = 7, HEART = 8, NOTE = 9, PERSON = 10, DISC = 11;

    private final int type;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint background;
    private final Path path = new Path();

    Icon(int type, int color) {
        this(type, color, 0);
    }

    /** With a background colour the icon is drawn smaller, as a placeholder tile. */
    Icon(int type, int color, int backgroundColor) {
        this.type = type;
        fill.setColor(color);
        fill.setStyle(Paint.Style.FILL);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        if (backgroundColor != 0) {
            background = new Paint();
            background.setColor(backgroundColor);
        } else {
            background = null;
        }
    }

    void setColor(int color) {
        fill.setColor(color);
        stroke.setColor(color);
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        if (background != null) {
            canvas.drawRect(b, background);
        }
        float size = Math.min(b.width(), b.height()) * (background != null ? 0.6f : 1f);
        canvas.save();
        canvas.translate(b.exactCenterX() - size / 2, b.exactCenterY() - size / 2);
        canvas.scale(size / 24f, size / 24f);
        path.reset();

        switch (type) {
            case PLAY:
                polygon(8, 5, 19, 12, 8, 19);
                canvas.drawPath(path, fill);
                break;
            case PAUSE:
                canvas.drawRect(6, 5, 10, 19, fill);
                canvas.drawRect(14, 5, 18, 19, fill);
                break;
            case NEXT:
                polygon(6, 6, 15, 12, 6, 18);
                canvas.drawPath(path, fill);
                canvas.drawRect(16, 6, 18, 18, fill);
                break;
            case PREV:
                polygon(18, 6, 9, 12, 18, 18);
                canvas.drawPath(path, fill);
                canvas.drawRect(6, 6, 8, 18, fill);
                break;
            case SHUFFLE:
                line(3, 7, 7, 7, 15, 17, 20, 17);
                line(3, 17, 7, 17, 15, 7, 20, 7);
                line(18, 4.5f, 20.5f, 7, 18, 9.5f);
                line(18, 14.5f, 20.5f, 17, 18, 19.5f);
                canvas.drawPath(path, stroke);
                break;
            case SEARCH:
                canvas.drawCircle(10.5f, 10.5f, 6f, stroke);
                canvas.drawLine(15, 15, 20, 20, stroke);
                break;
            case BACK:
                line(15, 5, 8, 12, 15, 19);
                canvas.drawPath(path, stroke);
                break;
            case MENU:
                canvas.drawCircle(12, 5.5f, 1.8f, fill);
                canvas.drawCircle(12, 12, 1.8f, fill);
                canvas.drawCircle(12, 18.5f, 1.8f, fill);
                break;
            case HEART:
                path.moveTo(12, 20);
                path.cubicTo(2, 13, 3, 5, 8, 5);
                path.cubicTo(10, 5, 11.5f, 6.5f, 12, 8);
                path.cubicTo(12.5f, 6.5f, 14, 5, 16, 5);
                path.cubicTo(21, 5, 22, 13, 12, 20);
                path.close();
                canvas.drawPath(path, fill);
                break;
            case PERSON:
                canvas.drawCircle(12, 8.5f, 4f, fill);
                canvas.drawArc(new RectF(4, 14, 20, 28), 180, 180, true, fill);
                break;
            case DISC:
                canvas.drawCircle(12, 12, 8f, stroke);
                canvas.drawCircle(12, 12, 2f, fill);
                break;
            case NOTE:
            default:
                canvas.drawOval(new RectF(5, 14.5f, 11, 19.5f), fill);
                canvas.drawRect(9.4f, 5, 11, 17, fill);
                polygon(11, 5, 18, 7, 18, 10.5f, 11, 8.5f);
                canvas.drawPath(path, fill);
                break;
        }
        canvas.restore();
    }

    private void polygon(float... p) {
        path.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) {
            path.lineTo(p[i], p[i + 1]);
        }
        path.close();
    }

    private void line(float... p) {
        path.moveTo(p[0], p[1]);
        for (int i = 2; i < p.length; i += 2) {
            path.lineTo(p[i], p[i + 1]);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        fill.setAlpha(alpha);
        stroke.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        fill.setColorFilter(filter);
        stroke.setColorFilter(filter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
