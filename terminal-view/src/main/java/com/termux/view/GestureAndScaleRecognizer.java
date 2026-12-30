package com.termux.view;

import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

/** A combination of {@link GestureDetector} and {@link ScaleGestureDetector}. */
final class GestureAndScaleRecognizer {

    public interface Listener {
        boolean onSingleTapUp(MotionEvent e);

        boolean onScroll(MotionEvent e2, float dx, float dy);

        boolean onFling(MotionEvent e, float velocityX, float velocityY);

        boolean onScale(float focusX, float focusY, float scale);

        default void onScaleEnd() {}

        boolean onDown(float x, float y);

        boolean onUp(MotionEvent e);

        void onLongPress(MotionEvent e);
    }

    private final GestureDetector mGestureDetector;
    private final ScaleGestureDetector mScaleDetector;
    final Listener mListener;
    private boolean suppressUp = true;
    private boolean singleTap;
    private boolean multiPointer;

    public GestureAndScaleRecognizer(Context context, Listener listener) {
        mListener = listener;

        GestureDetector.SimpleOnGestureListener gestures = new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                return mListener.onScroll(e2, dx, dy);
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                return mListener.onFling(e2, velocityX, velocityY);
            }

            @Override
            public boolean onDown(MotionEvent e) {
                return mListener.onDown(e.getX(), e.getY());
            }

            @Override
            public void onLongPress(MotionEvent e) {
                mListener.onLongPress(e);
                suppressUp = true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                singleTap = true;
                return true;
            }
        };
        mGestureDetector = new GestureDetector(context, gestures, null, true /* ignoreMultitouch */);
        // Use the no-op double-tap callbacks so the second UP cannot open a link again.
        // The first tap still dispatches on UP, without waiting for onSingleTapConfirmed.
        mGestureDetector.setOnDoubleTapListener(gestures);

        mScaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                return mListener.onScale(detector.getFocusX(), detector.getFocusY(), detector.getScaleFactor());
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                mListener.onScaleEnd();
            }
        });
        mScaleDetector.setQuickScaleEnabled(false);
    }

    public void onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            suppressUp = false;
            multiPointer = false;
        } else if (action == MotionEvent.ACTION_CANCEL) {
            suppressUp = true;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN || (!multiPointer && event.getPointerCount() > 1)) {
            suppressUp = true;
            if (!multiPointer) {
                multiPointer = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                try {
                    mGestureDetector.onTouchEvent(cancel);
                } finally {
                    cancel.recycle();
                }
            }
        }
        singleTap = false;
        if (!multiPointer) {
            mGestureDetector.onTouchEvent(event);
        }
        mScaleDetector.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            multiPointer = false;
        }
        if (action == MotionEvent.ACTION_UP && !suppressUp) {
            suppressUp = true;
            if (!mListener.onUp(event) && singleTap) mListener.onSingleTapUp(event);
        }
    }

    public boolean isInProgress() {
        return mScaleDetector.isInProgress();
    }

}
