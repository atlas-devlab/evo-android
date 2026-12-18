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
    enum Style { VINYL, AMBIENT, PULSE }

    private static final int MIDNIGHT = 0xff0b1019;
    private static final int NAVY = 0xff111725;
    private static final int MINT = 0xffaaffcc;
    private static final float TWO_PI = (float) (Math.PI * 2.0);
    private static final int PULSE_BAR_COUNT = 9;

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
    private Shader ambientMint;
    private Shader ambientIndigo;
    private Shader pulseGradient;
    private float cornerRadius;
    private float ambientRadius;
    private float pulseBarWidth;
    private float pulseBaseline;
    private float pulseMaxHeight;
    private float recordX;
    private float recordY;
    private float recordRadius;
    private float phase;
    private boolean playing;
    private boolean effectsEnabled = true;
    private Style effectStyle = Style.VINYL;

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

    void setEffectStyle(Style style) {
        Style selected = style == null ? Style.VINYL : style;
        if (effectStyle != selected) {
            effectStyle = selected;
            invalidate();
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
        ambientRadius = side * 0.63f;
        ambientMint = ambientGlow(0xff70f5c2);
        ambientIndigo = ambientGlow(0xff8a94f8);
        pulseBarWidth = Math.min(dp(4.5f), side * 0.029f);
        pulseBaseline = card.bottom - Math.min(dp(15), side * 0.10f);
        pulseMaxHeight = Math.min(dp(27), side * 0.15f);
        pulseGradient = new LinearGradient(0f, pulseBaseline - pulseMaxHeight, 0f, pulseBaseline,
                0xffd5fff0, 0xff4caa96, Shader.TileMode.CLAMP);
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
        boolean hasCover = hasArtwork();
        if (hasCover) {
            paint.setShader(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(NAVY);
            canvas.drawRect(card, paint);
            paint.setColor(0xffffffff);
            canvas.drawBitmap(artwork, null, artworkBounds, paint);
            fillCard(canvas, coverShade);
        } else {
            drawRecord(canvas);
        }
        if (motion.isRunning()) {
            drawEffect(canvas, hasCover);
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
    }

    private void drawEffect(Canvas canvas, boolean hasCover) {
        switch (effectStyle) {
            case VINYL -> {
                if (hasCover) {
                    drawCoverAccent(canvas);
                } else {
                    drawOrbitAccent(canvas);
                }
            }
            case AMBIENT -> drawAmbient(canvas, hasCover);
            case PULSE -> drawPulse(canvas, hasCover);
        }
    }

    private Shader ambientGlow(int color) {
        int rgb = color & 0x00ffffff;
        return new RadialGradient(0f, 0f, ambientRadius,
                new int[]{color, 0x64000000 | rgb, rgb},
                new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
    }

    private void drawAmbient(Canvas canvas, boolean hasCover) {
        float sway = (float) Math.sin(phase);
        float drift = (float) Math.cos(phase);
        int opacity = hasCover ? 52 : 78;
        paint.setStyle(Paint.Style.FILL);
        drawAmbientGlow(canvas, ambientMint,
                card.left + card.width() * (0.13f + 0.15f * sway),
                card.bottom - card.height() * (0.06f + 0.10f * drift),
                opacity + Math.round(13f * drift));
        drawAmbientGlow(canvas, ambientIndigo,
                card.right - card.width() * (0.10f + 0.13f * drift),
                card.top + card.height() * (0.12f - 0.10f * sway),
                opacity - Math.round(13f * drift));
    }

    private void drawAmbientGlow(Canvas canvas, Shader shader, float x, float y, int opacity) {
        int saved = canvas.save();
        canvas.translate(x, y);
        paint.setColor(0xffffffff);
        paint.setAlpha(opacity);
        paint.setShader(shader);
        canvas.drawCircle(0f, 0f, ambientRadius, paint);
        paint.setShader(null);
        canvas.restoreToCount(saved);
    }

    private void drawPulse(Canvas canvas, boolean hasCover) {
        float spacing = pulseBarWidth * 1.65f;
        float centerBar = (PULSE_BAR_COUNT - 1) / 2f;
        float left = card.centerX() - spacing * centerBar - pulseBarWidth / 2f;
        float rounding = pulseBarWidth / 2f;
        float horizontalPadding = pulseBarWidth * 1.9f;
        float verticalPadding = pulseBarWidth * 1.3f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(hasCover ? 0xb20b1019 : 0x99111725);
        accent.set(left - horizontalPadding, pulseBaseline - pulseMaxHeight - verticalPadding,
                card.centerX() * 2f - left + horizontalPadding, pulseBaseline + verticalPadding);
        canvas.drawRoundRect(accent, horizontalPadding, horizontalPadding, paint);

        // The bars use elapsed animation time and have no audio input.
        paint.setColor(0xffe6fff7);
        paint.setShader(pulseGradient);
        for (int bar = 0; bar < PULSE_BAR_COUNT; bar++) {
            float envelope = 1f - 0.38f * Math.abs(bar - centerBar) / centerBar;
            float height = pulseMaxHeight * envelope * (0.62f
                    + 0.21f * (float) Math.sin(2f * phase - bar * 0.78f)
                    + 0.13f * (float) Math.cos(3f * phase + bar * 0.64f));
            float x = left + bar * spacing;
            accent.set(x, pulseBaseline - height, x + pulseBarWidth, pulseBaseline);
            canvas.drawRoundRect(accent, rounding, rounding, paint);
        }
        paint.setShader(null);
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
