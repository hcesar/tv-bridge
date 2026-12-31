package com.henrique.tvremote;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.widget.ImageView;

/** Shows the TV screenshot (letterboxed) and reports taps as fractions of the image. */
final class ScreenView extends ImageView {
    interface TapListener {
        void onTap(double nx, double ny);
    }

    private final GestureDetector detector;
    private TapListener listener;

    ScreenView(Context context) {
        super(context);
        setScaleType(ScaleType.FIT_CENTER);
        setContentDescription("TV screen. Tap to click that point on the TV.");
        detector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                tap(e.getX(), e.getY());
                return true;
            }
        });
    }

    void setTapListener(TapListener listener) {
        this.listener = listener;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return detector.onTouchEvent(event);
    }

    private void tap(float x, float y) {
        Drawable image = getDrawable();
        Matrix inverse = new Matrix();
        if (listener == null || image == null || !getImageMatrix().invert(inverse)) return;
        float[] point = {x - getPaddingLeft(), y - getPaddingTop()};
        inverse.mapPoints(point);
        double nx = point[0] / image.getIntrinsicWidth();
        double ny = point[1] / image.getIntrinsicHeight();
        if (nx < 0 || ny < 0 || nx >= 1 || ny >= 1) return; // letterbox
        performClick();
        // The TV rejects a point that rounds to its width/height.
        listener.onTap(Math.min(nx, 0.999), Math.min(ny, 0.999));
    }
}
