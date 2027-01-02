package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.Property;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import java.util.ArrayList;
import java.util.WeakHashMap;

/**
 * iGram: кнопки, которые сливаются, как капли (по шаблону drops.html).
 * Числа сняты покадрово с экрана айфона: кнопка идёт за пальцем на 20·tanh(dx/330),
 * растёт на 17 точек, пружина «держат» 26/0.63 и «отпустили» 15.7/0.37.
 * Слой цвета размыт и снова сделан резким (фильтр Лукаса Беббера, css-tricks.com/gooey-effect):
 * где тумана от двух кнопок хватает, между ними вырастает перемычка.
 */
public final class IgDrops {

    private IgDrops() {
    }

    public static final float GROW = 17f;
    public static final float HELD_SPEED = 26f, HELD_CALM = .63f;
    public static final float FREE_SPEED = 15.7f, FREE_CALM = .37f;
    public static final float LIT = .2f;

    static boolean calm() {
        return Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled();
    }

    /** Пружина с точным ответом через dt секунд: на 60 и 120 Гц движение одинаковое. */
    public static final class Spring {
        public float at, to, v;

        public void step(float dt, float speed, float calm) {
            final float c = Math.min(calm, .99f), k = c * speed, w = (float) (speed * Math.sqrt(1 - c * c));
            final float a = at - to, b = (v + k * a) / w;
            final float f = (float) Math.exp(-k * dt), cos = (float) Math.cos(w * dt), sin = (float) Math.sin(w * dt);
            at = to + f * (a * cos + b * sin);
            v = f * ((b * w - a * k) * cos - (a * w + b * k) * sin);
        }

        public boolean still(float near) {
            return Math.abs(at - to) < near && Math.abs(v) < near * 10;
        }

        public void jump(float x) {
            at = to = x;
            v = 0;
        }
    }

    /** Та же пружина как интерполятор для обычных аниматоров: от 0 к 1 за duration секунд. */
    public static final class SpringInterpolator implements TimeInterpolator {
        private final float speed, calm, seconds;

        public SpringInterpolator(float speed, float calm, float seconds) {
            this.speed = speed;
            this.calm = calm;
            this.seconds = seconds;
        }

        @Override
        public float getInterpolation(float t) {
            if (t >= 1f) return 1f;
            final float c = Math.min(calm, .99f), k = c * speed, w = (float) (speed * Math.sqrt(1 - c * c));
            final float s = t * seconds, a = -1f, b = k * a / w;
            final float f = (float) Math.exp(-k * s);
            return 1f + f * (float) (a * Math.cos(w * s) + b * Math.sin(w * s));
        }
    }

    // ───────── нажатие без пальца: кнопка растёт на 17 точек и отпружинивает ─────────

    private static final WeakHashMap<View, Float> pressed = new WeakHashMap<>();

    public static final Property<View, Float> PRESS = new Property<View, Float>(Float.class, "igPress") {
        @Override
        public Float get(View view) {
            final Float p = pressed.get(view);
            return p == null ? 0f : p;
        }

        @Override
        public void set(View view, Float p) {
            pressed.put(view, p);
            final float side = Math.max(1, Math.max(view.getWidth(), view.getHeight()));
            final float s = 1f + dp(GROW) / side * p;
            view.setScaleX(s);
            view.setScaleY(s);
        }
    };

    /** Замена ScaleStateListAnimator: вместо «сжаться» — вырасти, как на айфоне. */
    public static StateListAnimator pressAnimator(View view) {
        final ObjectAnimator down = ObjectAnimator.ofFloat(view, PRESS, 1f);
        down.setDuration(calm() ? 1 : 320);
        down.setInterpolator(new SpringInterpolator(HELD_SPEED, HELD_CALM, .32f));
        final ObjectAnimator up = ObjectAnimator.ofFloat(view, PRESS, 0f);
        up.setDuration(calm() ? 1 : 750);
        up.setInterpolator(new SpringInterpolator(FREE_SPEED, FREE_CALM, .75f));
        final StateListAnimator list = new StateListAnimator();
        list.addState(new int[]{android.R.attr.state_pressed}, down);
        list.addState(new int[0], up);
        return list;
    }

    // ───────── кнопка под пальцем: идёт за ним, растёт и вытягивается ─────────

    public static final class Pull implements View.OnTouchListener, Choreographer.FrameCallback {
        public final View view;
        public final Spring press = new Spring(), light = new Spring(), x = new Spring(), y = new Spring();
        public float roomLeft = dp(20), roomRight = dp(20), roomUp = dp(20), roomDown = dp(20);
        private final Runnable onFrame;
        private boolean held, far, running;
        private float fromX, fromY;
        private long last;

        private Pull(View view, Runnable onFrame) {
            this.view = view;
            this.onFrame = onFrame;
        }

        /** Вешает обработчик касаний: годится только для кнопок, у которых своего нет. */
        @SuppressLint("ClickableViewAccessibility")
        public static Pull attach(View view, @Nullable Runnable onFrame) {
            final Pull pull = new Pull(view, onFrame);
            view.setOnTouchListener(pull);
            return pull;
        }

        private static float follow(float d) {
            return dp(20) * (float) Math.tanh(d / dp(330));
        }

        private static float clamp(float v, float min, float max) {
            return Math.max(min, Math.min(max, v));
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    held = true;
                    far = false;
                    fromX = e.getRawX();
                    fromY = e.getRawY();
                    press.to = light.to = 1;
                    wake();
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    if (!held) return false;
                    final float dx = e.getRawX() - fromX, dy = e.getRawY() - fromY;
                    x.to = clamp(follow(dx), -roomLeft, roomRight);
                    y.to = clamp(follow(dy), -roomUp, roomDown);
                    if (Math.hypot(dx, dy) > dp(8)) far = true;
                    wake();
                    return false;
                }
                case MotionEvent.ACTION_UP:
                    release();
                    if (far) {
                        // кнопку тянули, а не нажимали — значит, и нажатия не было
                        final MotionEvent c = MotionEvent.obtain(e);
                        c.setAction(MotionEvent.ACTION_CANCEL);
                        v.onTouchEvent(c);
                        c.recycle();
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_CANCEL:
                    release();
                    return false;
            }
            return false;
        }

        private void release() {
            held = false;
            press.to = light.to = x.to = y.to = 0;
            wake();
        }

        private void wake() {
            if (!running) {
                running = true;
                last = 0;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long nanos) {
            final float dt = last == 0 ? 1 / 60f : Math.min(.05f, (nanos - last) / 1e9f);
            last = nanos;
            final float speed = calm() ? 30 : held ? HELD_SPEED : FREE_SPEED, c = calm() ? 1 : held ? HELD_CALM : FREE_CALM;
            press.step(dt, speed, c);
            x.step(dt, speed, c);
            y.step(dt, speed, c);
            light.step(dt, held ? 60 : 16, 1);
            final boolean still = !held && press.still(.003f) && light.still(.003f) && x.still(.05f) && y.still(.05f);
            if (still) {
                press.jump(0);
                light.jump(0);
                x.jump(0);
                y.jump(0);
                running = false;
            }
            apply();
            if (onFrame != null) onFrame.run();
            if (running) Choreographer.getInstance().postFrameCallback(this);
        }

        private static float stretch(float x, float w) {
            return 1 + 1.5f * x / w;
        }

        public float light() {
            return clamp(light.at, 0, 1);
        }

        private void apply() {
            final float side = Math.max(1, Math.max(view.getWidth(), view.getHeight()));
            final float grow = 1 + dp(GROW) / side * press.at;
            final float along = (float) Math.sqrt(stretch(Math.abs(x.at), side * grow) / stretch(Math.abs(y.at), side * grow));
            view.setTranslationX(x.at);
            view.setTranslationY(y.at);
            view.setScaleX(grow * along);
            view.setScaleY(grow / along);
        }
    }

    // ───────── слой цвета под кнопками: размытие и резкость = перемычки ─────────

    public static final class Layer extends View {
        private final ArrayList<View> keys = new ArrayList<>();
        private final ArrayList<Pull> pulls = new ArrayList<>();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int color;
        private float radius;

        public Layer(Context context) {
            super(context);
            if (Build.VERSION.SDK_INT >= 31) {
                final ColorMatrix sharp = new ColorMatrix(new float[]{
                    1, 0, 0, 0, 0,
                    0, 1, 0, 0, 0,
                    0, 0, 1, 0, 0,
                    0, 0, 0, 20, -9.5f * 255
                });
                final float blur = dp(8);
                setRenderEffect(RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(sharp),
                    RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL)));
            }
        }

        /** radius ≤ 0 — капсула. */
        public void setLook(int color, float radius) {
            this.color = color;
            this.radius = radius;
            invalidate();
        }

        public Pull add(View key) {
            keys.add(key);
            final Pull pull = Pull.attach(key, this::invalidate);
            pulls.add(pull);
            return pull;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            for (int i = 0; i < keys.size(); i++) {
                final View k = keys.get(i);
                if (k.getVisibility() != VISIBLE || k.getWidth() == 0) continue;
                final float cx = k.getLeft() + k.getWidth() / 2f + k.getTranslationX() - getLeft();
                final float cy = k.getTop() + k.getHeight() / 2f + k.getTranslationY() - getTop();
                final float hw = k.getWidth() * k.getScaleX() / 2f, hh = k.getHeight() * k.getScaleY() / 2f;
                final float r = radius > 0 ? radius * Math.min(k.getScaleX(), k.getScaleY()) : Math.min(hw, hh);
                rect.set(cx - hw, cy - hh, cx + hw, cy + hh);
                paint.setColor(ColorUtils.blendARGB(color, Color.WHITE, LIT * pulls.get(i).light() * .5f));
                canvas.drawRoundRect(rect, r, r, paint);
            }
        }
    }

    // ───────── фон меню: скругление как в menu.html ─────────

    public static final class PopupBackground extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect pad;
        private final RectF rect = new RectF();
        private final float radius;

        public PopupBackground(Rect pad, float radius) {
            this.pad = new Rect(pad);
            this.radius = radius;
            fill.setColor(Color.WHITE);
            if (Build.VERSION.SDK_INT >= 28) {
                fill.setShadowLayer(dp(12), 0, dp(4), 0x30000000);
            }
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            final Rect b = getBounds();
            rect.set(b.left + pad.left, b.top + pad.top, b.right - pad.right, b.bottom - pad.bottom);
            if (rect.width() <= 0 || rect.height() <= 0) return;
            final float r = Math.min(radius, Math.min(rect.width(), rect.height()) / 2f);
            canvas.drawRoundRect(rect, r, r, fill);
        }

        @Override
        public boolean getPadding(@NonNull Rect padding) {
            padding.set(pad);
            return true;
        }

        @Override
        public void setAlpha(int alpha) {
            fill.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public int getAlpha() {
            return fill.getAlpha();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            fill.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
