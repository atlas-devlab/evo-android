// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

final class EvoIcon extends Drawable {
    enum Kind { LIBRARY, PLAYLIST, SPORT, DISC, PLAY, PAUSE, PREVIOUS, NEXT, SEARCH, CHEVRON, CHECK }

    private static final float GRID = 24f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();
    private final int sizePx;
    private final int colorAlpha;
    private final boolean mirrored;
    private int alpha = 255;

    EvoIcon(Kind kind, int color, int sizePx) {
        this.sizePx = Math.max(0, sizePx);
        this.colorAlpha = Color.alpha(color);
        this.mirrored = kind == Kind.PREVIOUS;
        paint.setColor(color);
        paint.setStyle(switch (kind) {
            case PLAY, PAUSE, PREVIOUS, NEXT -> Paint.Style.FILL;
            default -> Paint.Style.STROKE;
        });
        paint.setStrokeWidth(1.8f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        buildShape(kind);
        setBounds(0, 0, this.sizePx, this.sizePx);
    }

    private void buildShape(Kind kind) {
        switch (kind) {
            case LIBRARY -> {
                shape.addRoundRect(7f, 4f, 20.5f, 18.5f, 2.25f, 2.25f, Path.Direction.CW);
                shape.moveTo(3.5f, 7.5f);
                shape.lineTo(3.5f, 18.5f);
                shape.quadTo(3.5f, 21.5f, 6.5f, 21.5f);
                shape.lineTo(17f, 21.5f);
                shape.addCircle(12f, 13.5f, 1.65f, Path.Direction.CW);
                shape.moveTo(13.65f, 13.5f);
                shape.lineTo(13.65f, 8.25f);
                shape.lineTo(16.9f, 9.2f);
            }
            case PLAYLIST -> {
                line(4.2f, 6.5f, 19.8f, 6.5f);
                line(4.2f, 11.5f, 15.4f, 11.5f);
                line(4.2f, 16.5f, 10.5f, 16.5f);
                shape.moveTo(15f, 14.5f);
                shape.lineTo(20.3f, 17.6f);
                shape.lineTo(15f, 20.7f);
                shape.close();
            }
            case SPORT -> {
                shape.moveTo(13.6f, 3f);
                shape.lineTo(5.2f, 13f);
                shape.lineTo(11f, 13f);
                shape.lineTo(9.4f, 21f);
                shape.lineTo(18.9f, 10.3f);
                shape.lineTo(12.6f, 10.3f);
                shape.close();
            }
            case DISC -> {
                shape.addCircle(12f, 12f, 8.7f, Path.Direction.CW);
                shape.addCircle(12f, 12f, 2.15f, Path.Direction.CW);
                shape.addArc(6.5f, 6.5f, 17.5f, 17.5f, 194f, 61f);
                shape.addArc(6.5f, 6.5f, 17.5f, 17.5f, 14f, 61f);
            }
            case PLAY -> triangle(7.7f, 20f, 6.7f);
            case PAUSE -> {
                shape.addRoundRect(6.25f, 5f, 10.35f, 19f, 1.15f, 1.15f, Path.Direction.CW);
                shape.addRoundRect(13.65f, 5f, 17.75f, 19f, 1.15f, 1.15f, Path.Direction.CW);
            }
            case PREVIOUS, NEXT -> {
                triangle(5f, 16.3f, 5.8f);
                shape.addRoundRect(17.65f, 5.8f, 19.95f, 18.2f, 0.9f, 0.9f, Path.Direction.CW);
            }
            case SEARCH -> {
                shape.addCircle(10.3f, 10.3f, 5.55f, Path.Direction.CW);
                line(14.25f, 14.25f, 19.8f, 19.8f);
            }
            case CHEVRON -> {
                shape.moveTo(9f, 5.6f);
                shape.lineTo(15.4f, 12f);
                shape.lineTo(9f, 18.4f);
            }
            case CHECK -> {
                shape.moveTo(4.8f, 12.35f);
                shape.lineTo(9.35f, 16.9f);
                shape.lineTo(19.2f, 7.15f);
            }
        }
    }

    private void line(float startX, float startY, float endX, float endY) {
        shape.moveTo(startX, startY);
        shape.lineTo(endX, endY);
    }

    private void triangle(float left, float right, float halfHeight) {
        float top = 12f - halfHeight;
        float bottom = 12f + halfHeight;
        shape.moveTo(left, top + 0.95f);
        shape.quadTo(left, top - 0.25f, left + 1.05f, top + 0.3f);
        shape.lineTo(right - 0.65f, 11.3f);
        shape.quadTo(right + 0.35f, 12f, right - 0.65f, 12.7f);
        shape.lineTo(left + 1.05f, bottom - 0.3f);
        shape.quadTo(left, bottom + 0.25f, left, bottom - 0.95f);
        shape.close();
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        float side = Math.min(bounds.width(), bounds.height());
        if (side <= 0f || paint.getAlpha() == 0) {
            return;
        }
        int saved = canvas.save();
        canvas.translate(bounds.exactCenterX() - side / 2f, bounds.exactCenterY() - side / 2f);
        canvas.scale(side / GRID, side / GRID);
        if (mirrored) {
            canvas.scale(-1f, 1f, GRID / 2f, GRID / 2f);
        }
        canvas.drawPath(shape, paint);
        canvas.restoreToCount(saved);
    }

    @Override
    public int getIntrinsicWidth() {
        return sizePx;
    }

    @Override
    public int getIntrinsicHeight() {
        return sizePx;
    }

    @Override
    public int getAlpha() {
        return alpha;
    }

    @Override
    public void setAlpha(int alpha) {
        if (this.alpha != alpha) {
            this.alpha = alpha;
            paint.setAlpha((colorAlpha * alpha + 127) / 255);
            invalidateSelf();
        }
    }

    @Override
    public ColorFilter getColorFilter() {
        return paint.getColorFilter();
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        if (paint.getColorFilter() != filter) {
            paint.setColorFilter(filter);
            invalidateSelf();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return paint.getAlpha() == 0 ? PixelFormat.TRANSPARENT : PixelFormat.TRANSLUCENT;
    }
}
