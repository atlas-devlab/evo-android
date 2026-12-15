// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.animation.ValueAnimator;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.animation.LinearInterpolator;

final class PlaybackArtView extends View {
    private static final int MIDNIGHT = 0xff0b1019;
    private static final int NAVY = 0xff111725;
    private static final int MINT = 0xffaaffcc;
    private static final float TWO_PI = (float) (Math.PI * 2.0);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clipping = new Path();
    private final RectF card = new RectF();
    private final RectF artworkBounds = new RectF();
    private final RectF orbit = new RectF();
    private final RectF accent = new RectF();
    private final float density;
    private final ValueAnimator motion;
    private final ContentObserver animatorScaleObserver;

    private Bitmap artwork;
    private Shader cardGradient;
    private Shader cardGlow;
    private Shader recordGradient;
    private Shader labelGradient;
    private Shader coverShade;
    private float cornerRadius;
    private float recordX;
    private float recordY;
    private float recordRadius;
    private float phase;
    private boolean playing;
    private boolean effectsEnabled = true;

    PlaybackArtView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);

        motion = ValueAnimator.ofFloat(0f, 1f);
        motion.setDuration(9600);
        motion.setRepeatCount(ValueAnimator.INFINITE);
        motion.setInterpolator(new LinearInterpolator());
        motion.addUpdateListener(animator -> {
            if (!ValueAnimator.areAnimatorsEnabled()) {
                stopMotion();
                return;
            }
            phase = animator.getAnimatedFraction() * TWO_PI;
            invalidate();
        });
        animatorScaleObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                updateMotion();
            }
        };
    }

    void setArtwork(Bitmap artwork) {
        if (this.artwork == artwork) {
            return;
        }
        this.artwork = artwork;
        updateArtworkBounds();
        invalidate();
    }

    void setPlaying(boolean playing) {
        if (this.playing != playing) {
            this.playing = playing;
            updateMotion();
        }
    }

    void setEffectsEnabled(boolean enabled) {
        if (effectsEnabled != enabled) {
            effectsEnabled = enabled;
            updateMotion();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = resolveSize(Math.max(getSuggestedMinimumWidth(), Math.round(dp(240))), widthMeasureSpec);
        int height = resolveSize(Math.max(getSuggestedMinimumHeight(), width), heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (width <= 0 || height <= 0) {
            card.setEmpty();
            stopMotion();
            return;
        }
        float side = Math.min(width, height);
        float inset = Math.min(dp(1), side / 4f);
        cornerRadius = Math.min(dp(24), side / 6f);
        card.set(inset, inset, width - inset, height - inset);
        clipping.reset();
        clipping.addRoundRect(card, cornerRadius, cornerRadius, Path.Direction.CW);

        recordX = width * 0.50f;
        recordY = height * 0.52f;
        recordRadius = side * 0.31f;
        float orbitRadius = side * 0.393f;
        orbit.set(recordX - orbitRadius, recordY - orbitRadius,
                recordX + orbitRadius, recordY + orbitRadius);

        cardGradient = new LinearGradient(0, height, width, 0,
                new int[]{MIDNIGHT, NAVY, 0xff20374a}, null, Shader.TileMode.CLAMP);
        cardGlow = new RadialGradient(width * 0.82f, height * 0.22f, side * 0.72f,
                new int[]{0x80598584, 0x38365971, 0x00365971},
                new float[]{0f, 0.43f, 1f}, Shader.TileMode.CLAMP);
        recordGradient = new LinearGradient(recordX - recordRadius, recordY - recordRadius,
                recordX + recordRadius, recordY + recordRadius,
                new int[]{0xff39545e, 0xff10212d, 0xff0b1420, 0xff294450, MIDNIGHT},
                new float[]{0f, 0.24f, 0.56f, 0.76f, 1f}, Shader.TileMode.CLAMP);
        labelGradient = new LinearGradient(recordX - recordRadius / 3f, recordY - recordRadius / 3f,
                recordX + recordRadius / 3f, recordY + recordRadius / 3f,
                0xff3d6c69, 0xff172d39, Shader.TileMode.CLAMP);
        coverShade = new LinearGradient(0f, height * 0.78f, 0f, height,
                0x000b1019, 0x780b1019, Shader.TileMode.CLAMP);
        updateArtworkBounds();
        updateMotion();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (card.isEmpty()) {
            return;
        }
        int saved = canvas.save();
        canvas.clipPath(clipping);
        if (hasArtwork()) {
            paint.setShader(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(NAVY);
            canvas.drawRect(card, paint);
            paint.setColor(0xffffffff);
            canvas.drawBitmap(artwork, null, artworkBounds, paint);
            fillCard(canvas, coverShade);
            if (motion.isRunning()) {
                drawCoverAccent(canvas);
            }
        } else {
            drawRecord(canvas);
        }
        canvas.restoreToCount(saved);

        paint.setShader(null);
        paint.setColor(0x447dabae);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        canvas.drawRoundRect(card, cornerRadius, cornerRadius, paint);
    }

    private void updateArtworkBounds() {
        if (!hasArtwork() || card.isEmpty()) {
            artworkBounds.setEmpty();
            return;
        }
        float scale = Math.max(card.width() / artwork.getWidth(), card.height() / artwork.getHeight());
        float halfWidth = artwork.getWidth() * scale / 2f;
        float halfHeight = artwork.getHeight() * scale / 2f;
        artworkBounds.set(card.centerX() - halfWidth, card.centerY() - halfHeight,
                card.centerX() + halfWidth, card.centerY() + halfHeight);
    }

    private boolean hasArtwork() {
        return artwork != null && !artwork.isRecycled();
    }

    private void fillCard(Canvas canvas, Shader shader) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xffffffff);
        paint.setShader(shader);
        canvas.drawRect(card, paint);
        paint.setShader(null);
    }

    private void drawRecord(Canvas canvas) {
        fillCard(canvas, cardGradient);
        fillCard(canvas, cardGlow);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(0x4089b7bc);
        canvas.drawArc(orbit, 198f, 117f, false, paint);
        paint.setColor(0x2698d7c3);
        canvas.drawArc(orbit, 22f, 109f, false, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xa5070d16);
        canvas.drawCircle(recordX, recordY + dp(4), recordRadius + dp(1), paint);
        paint.setColor(0xffffffff);
        paint.setShader(recordGradient);
        canvas.drawCircle(recordX, recordY, recordRadius, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setColor(0x54a5c9cc);
        canvas.drawCircle(recordX, recordY, recordRadius, paint);
        paint.setStrokeWidth(dp(0.65f));
        for (int groove = 0; groove < 11; groove++) {
            paint.setColor(groove % 3 == 0 ? 0x38739caa : 0x24739caa);
            canvas.drawCircle(recordX, recordY, recordRadius * (0.44f + groove * 0.05f), paint);
        }

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xffffffff);
        paint.setShader(labelGradient);
        canvas.drawCircle(recordX, recordY, recordRadius * 0.34f, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        paint.setColor(0x6cb8f3d9);
        canvas.drawCircle(recordX, recordY, recordRadius * 0.34f, paint);
        paint.setColor(0x48aaffcc);
        canvas.drawCircle(recordX, recordY, recordRadius * 0.25f, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(MINT);
        canvas.drawCircle(recordX, recordY, Math.max(dp(1.3f), recordRadius * 0.035f), paint);
        if (motion.isRunning()) {
            drawOrbitAccent(canvas);
        }
    }

    private void drawOrbitAccent(Canvas canvas) {
        float angle = 254f + (float) Math.sin(phase) * 34f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1.25f));
        paint.setColor(0x9eaaffcc);
        canvas.drawArc(orbit, angle - 12f, 12f, false, paint);

        double radians = Math.toRadians(angle);
        float dotX = orbit.centerX() + (float) Math.cos(radians) * orbit.width() / 2f;
        float dotY = orbit.centerY() + (float) Math.sin(radians) * orbit.height() / 2f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x38aaffcc);
        canvas.drawCircle(dotX, dotY, dp(4), paint);
        paint.setColor(MINT);
        canvas.drawCircle(dotX, dotY, dp(1.65f), paint);
    }

    private void drawCoverAccent(Canvas canvas) {
        float horizontalRoom = card.width() / 7f;
        float width = Math.min(dp(26), horizontalRoom);
        float right = card.right - cornerRadius - dp(2);
        float y = card.bottom - Math.min(dp(11), card.height() / 7f);
        float x = right - width / 2f + (float) Math.sin(phase) * width / 2f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x75b9ead6);
        accent.set(right - width, y - dp(0.6f), right, y + dp(0.6f));
        canvas.drawRoundRect(accent, dp(1), dp(1), paint);
        paint.setColor(MINT);
        canvas.drawCircle(x, y, dp(1.6f), paint);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getContext().getContentResolver().registerContentObserver(Settings.Global.getUriFor(
                Settings.Global.ANIMATOR_DURATION_SCALE), false, animatorScaleObserver);
        updateMotion();
    }

    @Override
    protected void onDetachedFromWindow() {
        getContext().getContentResolver().unregisterContentObserver(animatorScaleObserver);
        stopMotion();
        super.onDetachedFromWindow();
    }

    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible) {
            updateMotion();
        } else {
            stopMotion();
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            updateMotion();
        } else {
            stopMotion();
        }
    }

    private void updateMotion() {
        if (motion == null) {
            return;
        }
        if (playing && effectsEnabled && !card.isEmpty() && isAttachedToWindow() && isShown()
                && getWindowVisibility() == VISIBLE && ValueAnimator.areAnimatorsEnabled()) {
            if (!motion.isStarted()) {
                motion.start();
            }
        } else {
            stopMotion();
        }
    }

    private void stopMotion() {
        if (motion != null && motion.isStarted()) {
            motion.cancel();
            phase = 0f;
            invalidate();
        }
    }

    private float dp(float value) {
        return value * density;
    }
}
