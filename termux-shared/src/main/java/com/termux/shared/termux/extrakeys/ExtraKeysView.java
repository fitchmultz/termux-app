package com.termux.shared.termux.extrakeys;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.util.TypedValue;

import java.util.List;
import java.util.Set;

import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.stream.Collectors;

import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.GridLayout;
import android.widget.PopupWindow;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.util.TypedValueCompat;
import androidx.core.view.ViewCompat;

import com.google.android.material.button.MaterialButton;
import com.termux.shared.R;
import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.shared.theme.ThemeUtils;

/**
 * A {@link View} showing extra keys (such as Escape, Ctrl, Alt) not normally available on an Android soft
 * keyboards.
 *
 * To use it, add following to a layout file and import it in your activity layout file or inflate
 * it with a {@link androidx.viewpager.widget.ViewPager}.:
 * {@code
 * <?xml version="1.0" encoding="utf-8"?>
 * <com.termux.shared.termux.extrakeys.ExtraKeysView xmlns:android="http://schemas.android.com/apk/res/android"
 *     android:id="@+id/extra_keys"
 *     style="?android:attr/buttonBarStyle"
 *     android:layout_width="match_parent"
 *     android:layout_height="match_parent"
 *     android:layout_alignParentBottom="true"
 *     android:orientation="horizontal" />
 * }
 *
 * Then in your activity, get its reference by a call to {@link android.app.Activity#findViewById(int)}
 * or {@link LayoutInflater#inflate(int, ViewGroup)} if using {@link androidx.viewpager.widget.ViewPager}.
 * Then call {@link #setExtraKeysViewClient(IExtraKeysView)} and pass it the implementation of
 * {@link IExtraKeysView} so that you can receive callbacks. You can also override other values set
 * in {@link ExtraKeysView#ExtraKeysView(Context, AttributeSet)} by calling the respective functions.
 * If you extend {@link ExtraKeysView}, you can also set them in the constructor, but do call super().
 *
 * Call {@link ExtraKeysView#reload(ExtraKeysInfo)} to load and display the extra keys.
 *
 * Termux app defines the view in res/layout/view_terminal_toolbar_extra_keys and
 * inflates it in TerminalToolbarViewPager.instantiateItem() and sets the {@link ExtraKeysView} client
 * and calls {@link ExtraKeysView#reload(ExtraKeysInfo)}.
 * The {@link ExtraKeysInfo} is created by TermuxAppSharedProperties.setExtraKeys().
 * Then its got and the view height is adjusted in TermuxActivity.setTerminalToolbarHeight().
 * The client used is TermuxTerminalExtraKeys, which extends
 * {@link TerminalExtraKeys } to handle Termux app specific logic and
 * leave the rest to the super class.
 */
public final class ExtraKeysView extends GridLayout {

    /** The client for the {@link ExtraKeysView}. */
    public interface IExtraKeysView {

        /**
         * This is called by {@link ExtraKeysView} when a button is clicked. This is also called
         * for {@link #mRepetitiveKeys} and {@link ExtraKeyButton} that have a popup set.
         * However, this is not called for {@link #mSpecialButtons}, whose state can instead be read
         * via a call to {@link #readSpecialButton(SpecialButton, boolean)}.
         *
         * @param view The view that was clicked.
         * @param buttonInfo The {@link ExtraKeyButton} for the button that was clicked.
         *                   The button may be a {@link ExtraKeyButton#KEY_MACRO} set which can be
         *                   checked with a call to {@link ExtraKeyButton#isMacro()}.
         * @param button The {@link MaterialButton} that was clicked.
         */
        void onExtraKeyButtonClick(View view, ExtraKeyButton buttonInfo, MaterialButton button);

        /**
         * This is called by {@link ExtraKeysView} when a button is clicked so that the client
         * can perform any hepatic feedback. This is only called in the {@link MaterialButton.OnClickListener}
         * and not for every repeat. Its also called for {@link #mSpecialButtons}.
         *
         * @param view The view that was clicked.
         * @param buttonInfo The {@link ExtraKeyButton} for the button that was clicked.
         * @param button The {@link MaterialButton} that was clicked.
         * @return Return {@code true} if the client handled the feedback, otherwise {@code false}
         * so that {@link ExtraKeysView#performExtraKeyButtonHapticFeedback(View, ExtraKeyButton, MaterialButton)}
         * can handle it depending on system settings.
         */
        boolean performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton buttonInfo, MaterialButton button);

    }


    /** Defines the default value for {@link #mButtonTextColor} defined by current theme. */
    public static final int ATTR_BUTTON_TEXT_COLOR = R.attr.extraKeysButtonTextColor;
    /** Defines the default value for {@link #mButtonActiveTextColor} defined by current theme. */
    public static final int ATTR_BUTTON_ACTIVE_TEXT_COLOR = R.attr.extraKeysButtonActiveTextColor;
    /** Defines the default value for {@link #mButtonBackgroundColor} defined by current theme. */
    public static final int ATTR_BUTTON_BACKGROUND_COLOR = R.attr.extraKeysButtonBackgroundColor;
    /** Defines the default value for {@link #mButtonActiveBackgroundColor} defined by current theme. */
    public static final int ATTR_BUTTON_ACTIVE_BACKGROUND_COLOR = R.attr.extraKeysButtonActiveBackgroundColor;

    /** Defines the default fallback value for {@link #mButtonTextColor} if {@link #ATTR_BUTTON_TEXT_COLOR} is undefined. */
    public static final int DEFAULT_BUTTON_TEXT_COLOR = 0xFFFFFFFF;
    /** Defines the default fallback value for {@link #mButtonActiveTextColor} if {@link #ATTR_BUTTON_ACTIVE_TEXT_COLOR} is undefined. */
    public static final int DEFAULT_BUTTON_ACTIVE_TEXT_COLOR = 0xFF80DEEA;
    /** Defines the default fallback value for {@link #mButtonBackgroundColor} if {@link #ATTR_BUTTON_BACKGROUND_COLOR} is undefined. */
    public static final int DEFAULT_BUTTON_BACKGROUND_COLOR = 0x00000000;
    /** Defines the default fallback value for {@link #mButtonActiveBackgroundColor} if {@link #ATTR_BUTTON_ACTIVE_BACKGROUND_COLOR} is undefined. */
    public static final int DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR = 0xFF7F7F7F;



    /** Defines the minimum allowed duration in milliseconds for {@link #mLongPressTimeout}. */
    public static final int MIN_LONG_PRESS_DURATION = 200;
    /** Defines the maximum allowed duration in milliseconds for {@link #mLongPressTimeout}. */
    public static final int MAX_LONG_PRESS_DURATION = 3000;
    /** Defines the fallback duration in milliseconds for {@link #mLongPressTimeout}. */
    public static final int FALLBACK_LONG_PRESS_DURATION = 400;

    /** Defines the minimum allowed duration in milliseconds for {@link #mLongPressRepeatDelay}. */
    public static final int MIN_LONG_PRESS__REPEAT_DELAY = 5;
    /** Defines the maximum allowed duration in milliseconds for {@link #mLongPressRepeatDelay}. */
    public static final int MAX_LONG_PRESS__REPEAT_DELAY = 2000;
    /** Defines the default duration in milliseconds for {@link #mLongPressRepeatDelay}. */
    public static final int DEFAULT_LONG_PRESS_REPEAT_DELAY = 80;



    /** The implementation of the {@link IExtraKeysView} that acts as a client for the {@link ExtraKeysView}. */
    protected IExtraKeysView mExtraKeysViewClient;

    /** The map for the {@link SpecialButton} and their {@link SpecialButtonState}. Defaults to
     * the one returned by {@link #getDefaultSpecialButtons(ExtraKeysView)}. */
    protected Map<SpecialButton, SpecialButtonState> mSpecialButtons;

    /** The keys for the {@link SpecialButton} added to {@link #mSpecialButtons}. This is automatically
     * set when the call to {@link #setSpecialButtons(Map)} is made. */
    protected Set<String> mSpecialButtonsKeys;


    /**
     * The list of keys for which auto repeat of key should be triggered if its extra keys button
     * is long pressed. This is done by calling {@link IExtraKeysView#onExtraKeyButtonClick(View, ExtraKeyButton, MaterialButton)}
     * every {@link #mLongPressRepeatDelay} seconds after {@link #mLongPressTimeout} has passed.
     * The default keys are defined by {@link ExtraKeysConstants#PRIMARY_REPETITIVE_KEYS}.
     */
    protected List<String> mRepetitiveKeys;


    /** The text color for the extra keys button. Defaults to {@link #DEFAULT_BUTTON_TEXT_COLOR}. */
    protected int mButtonTextColor;
    /** The text color for the extra keys button when its active.
     * Defaults to {@link #DEFAULT_BUTTON_ACTIVE_TEXT_COLOR}. */
    protected int mButtonActiveTextColor;
    /** The background color for the extra keys button. Defaults to {@link #DEFAULT_BUTTON_BACKGROUND_COLOR}. */
    protected int mButtonBackgroundColor;
    /** The background color for the extra keys button when its active. Defaults to
     * {@link #DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR}. */
    protected int mButtonActiveBackgroundColor;

    /** Defines whether text for the extra keys button should be all capitalized automatically. */
    protected boolean mButtonTextAllCaps = true;


    /**
     * Defines the duration in milliseconds before a press turns into a long press. The default
     * duration used is the one returned by a call to {@link ViewConfiguration#getLongPressTimeout()}
     * which will return the system defined duration which can be changed in accessibility settings.
     * The duration must be in between {@link #MIN_LONG_PRESS_DURATION} and {@link #MAX_LONG_PRESS_DURATION},
     * otherwise {@link #FALLBACK_LONG_PRESS_DURATION} is used.
     */
    protected int mLongPressTimeout;

    /**
     * Defines the duration in milliseconds for the delay between trigger of each repeat of
     * {@link #mRepetitiveKeys}. The default value is defined by {@link #DEFAULT_LONG_PRESS_REPEAT_DELAY}.
     * The duration must be in between {@link #MIN_LONG_PRESS__REPEAT_DELAY} and
     * {@link #MAX_LONG_PRESS__REPEAT_DELAY}, otherwise {@link #DEFAULT_LONG_PRESS_REPEAT_DELAY} is used.
     */
    protected int mLongPressRepeatDelay;


    /** The popup window shown if {@link ExtraKeyButton#getPopup()} returns a {@code non-null} value
     * and a swipe up action is done on an extra key. */
    protected PopupWindow mPopupWindow;

    /** The button currently owning {@link #mPopupWindow}, if any. */
    private View mPopupOwnerView;

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** Active press state keyed per button view so multi-touch chords do not interfere. */
    private final Map<View, ExtraKeyPress> mActivePresses = new HashMap<>();

    private final class ExtraKeyPress {
        private int pointerId = MotionEvent.INVALID_POINTER_ID;
        private Runnable repeat;
        private SpecialButtonsLongHoldRunnable hold;
        /** Whether repetition or a long hold already acted, so the release must not click again. */
        private boolean handled;
        /** Whether the finger dragged off-key past touch slop, cancelling the tap. */
        private boolean cancelled;
        private float downX;
        private float downY;

        /** Cancel any pending repeat or long-hold callback for this press. */
        void cancel() {
            if (repeat != null) mHandler.removeCallbacks(repeat);
            repeat = null;
            if (hold != null) mHandler.removeCallbacks(hold);
            hold = null;
        }

        /** Cancel timers and clear all transient gesture flags. */
        void reset() {
            cancel();
            pointerId = MotionEvent.INVALID_POINTER_ID;
            handled = false;
            cancelled = false;
        }
    }
    private final Set<View> mPopupButtons = new HashSet<>();
    private final Paint mPopupIndicatorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ExtraKeyButton[][] configuredButtons;
    private boolean adaptiveRows;
    private boolean compactSingleRow;
    private float mButtonTextSizeSp;
    private int measuredCellWidth;


    public ExtraKeysView(Context context, AttributeSet attrs) {
        super(context, attrs);

        setRepetitiveKeys(ExtraKeysConstants.PRIMARY_REPETITIVE_KEYS);
        setSpecialButtons(getDefaultSpecialButtons(this));

        setButtonColors(
            ThemeUtils.getSystemAttrColor(context, ATTR_BUTTON_TEXT_COLOR, DEFAULT_BUTTON_TEXT_COLOR),
            ThemeUtils.getSystemAttrColor(context, ATTR_BUTTON_ACTIVE_TEXT_COLOR, DEFAULT_BUTTON_ACTIVE_TEXT_COLOR),
            ThemeUtils.getSystemAttrColor(context, ATTR_BUTTON_BACKGROUND_COLOR, DEFAULT_BUTTON_BACKGROUND_COLOR),
            ThemeUtils.getSystemAttrColor(context, ATTR_BUTTON_ACTIVE_BACKGROUND_COLOR, DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR));

        setLongPressTimeout(ViewConfiguration.getLongPressTimeout());
        setLongPressRepeatDelay(DEFAULT_LONG_PRESS_REPEAT_DELAY);
    }


    /** Get {@link #mExtraKeysViewClient}. */
    public IExtraKeysView getExtraKeysViewClient() {
        return mExtraKeysViewClient;
    }

    /** Set {@link #mExtraKeysViewClient}. */
    public void setExtraKeysViewClient(IExtraKeysView extraKeysViewClient) {
        mExtraKeysViewClient = extraKeysViewClient;
    }


    /** Returns a detached list of repetitive key names, or {@code null}. Access is on the UI thread. */
    public List<String> getRepetitiveKeys() {
        if (mRepetitiveKeys == null) return null;
        return mRepetitiveKeys.stream().map(String::new).collect(Collectors.toList());
    }

    /**
     * Retains {@code repetitiveKeys} without copying. Must not be {@code null}.
     * Set on the UI thread. The list remains shared until replaced or this view is released.
     * Callers needing to edit their list independently must pass a copy.
     */
    public void setRepetitiveKeys(@NonNull List<String> repetitiveKeys) {
        mRepetitiveKeys = repetitiveKeys;
    }


    /**
     * Returns a new map, or {@code null}, on the UI thread.
     * Its {@link SpecialButtonState} values are still the view's live objects, not snapshots.
     * Mutating the returned map does not configure the view; state changes remain shared.
     */
    public Map<SpecialButton, SpecialButtonState> getSpecialButtons() {
        if (mSpecialButtons == null) return null;
        return mSpecialButtons.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Returns a detached set of special key names, or {@code null}. Access is on the UI thread. */
    public Set<String> getSpecialButtonsKeys() {
        if (mSpecialButtonsKeys == null) return null;
        return mSpecialButtonsKeys.stream().map(String::new).collect(Collectors.toSet());
    }

    /**
     * Retains {@code specialButtons} and its live state values without copying, and derives the
     * special-key name set at this call. Must not be {@code null}. Set on the UI thread.
     * The view updates state and button references during use and layout reloads. Callers must not
     * independently change the retained map's membership; a replacement goes through this setter.
     * A caller needing separate modifier state must supply separate {@link SpecialButtonState}
     * values, not just a shallow map copy.
     */
    public void setSpecialButtons(@NonNull Map<SpecialButton, SpecialButtonState> specialButtons) {
        mSpecialButtons = specialButtons;
        mSpecialButtonsKeys = this.mSpecialButtons.keySet().stream().map(SpecialButton::getKey).collect(Collectors.toSet());
    }


    /**
     * Set the {@link ExtraKeysView} button colors.
     *
     * @param buttonTextColor The value for {@link #mButtonTextColor}.
     * @param buttonActiveTextColor The value for {@link #mButtonActiveTextColor}.
     * @param buttonBackgroundColor The value for {@link #mButtonBackgroundColor}.
     * @param buttonActiveBackgroundColor The value for {@link #mButtonActiveBackgroundColor}.
     */
    public void setButtonColors(int buttonTextColor, int buttonActiveTextColor, int buttonBackgroundColor, int buttonActiveBackgroundColor) {
        mButtonTextColor = buttonTextColor;
        mButtonActiveTextColor = buttonActiveTextColor;
        mButtonBackgroundColor = buttonBackgroundColor;
        mButtonActiveBackgroundColor = buttonActiveBackgroundColor;
    }


    /** Get {@link #mButtonTextColor}. */
    public int getButtonTextColor() {
        return mButtonTextColor;
    }

    /** Set {@link #mButtonTextColor}. */
    public void setButtonTextColor(int buttonTextColor) {
        mButtonTextColor = buttonTextColor;
    }


    /** Get {@link #mButtonActiveTextColor}. */
    public int getButtonActiveTextColor() {
        return mButtonActiveTextColor;
    }

    /** Set {@link #mButtonActiveTextColor}. */
    public void setButtonActiveTextColor(int buttonActiveTextColor) {
        mButtonActiveTextColor = buttonActiveTextColor;
    }


    /** Get {@link #mButtonBackgroundColor}. */
    public int getButtonBackgroundColor() {
        return mButtonBackgroundColor;
    }

    /** Set {@link #mButtonBackgroundColor}. */
    public void setButtonBackgroundColor(int buttonBackgroundColor) {
        mButtonBackgroundColor = buttonBackgroundColor;
    }


    /** Get {@link #mButtonActiveBackgroundColor}. */
    public int getButtonActiveBackgroundColor() {
        return mButtonActiveBackgroundColor;
    }

    /** Set {@link #mButtonActiveBackgroundColor}. */
    public void setButtonActiveBackgroundColor(int buttonActiveBackgroundColor) {
        mButtonActiveBackgroundColor = buttonActiveBackgroundColor;
    }

    /** Set {@link #mButtonTextAllCaps}. */
    public void setButtonTextAllCaps(boolean buttonTextAllCaps) {
        mButtonTextAllCaps = buttonTextAllCaps;
    }


    /** Get {@link #mLongPressTimeout}. */
    public int getLongPressTimeout() {
        return mLongPressTimeout;
    }

    /** Set {@link #mLongPressTimeout}. */
    public void setLongPressTimeout(int longPressDuration) {
        if (longPressDuration >= MIN_LONG_PRESS_DURATION && longPressDuration <= MAX_LONG_PRESS_DURATION) {
            mLongPressTimeout = longPressDuration;
        } else {
            mLongPressTimeout = FALLBACK_LONG_PRESS_DURATION;
        }
    }

    /** Get {@link #mLongPressRepeatDelay}. */
    public int getLongPressRepeatDelay() {
        return mLongPressRepeatDelay;
    }

    /** Set {@link #mLongPressRepeatDelay}. */
    public void setLongPressRepeatDelay(int longPressRepeatDelay) {
        if (longPressRepeatDelay >= MIN_LONG_PRESS__REPEAT_DELAY && longPressRepeatDelay <= MAX_LONG_PRESS__REPEAT_DELAY) {
            mLongPressRepeatDelay = longPressRepeatDelay;
        } else {
            mLongPressRepeatDelay = DEFAULT_LONG_PRESS_REPEAT_DELAY;
        }
    }


    /** Get the default map that can be used for {@link #mSpecialButtons}. */
    @NonNull
    public Map<SpecialButton, SpecialButtonState> getDefaultSpecialButtons(ExtraKeysView extraKeysView) {
        return new HashMap<SpecialButton, SpecialButtonState>() {{
            put(SpecialButton.CTRL, new SpecialButtonState(extraKeysView));
            put(SpecialButton.ALT, new SpecialButtonState(extraKeysView));
            put(SpecialButton.SHIFT, new SpecialButtonState(extraKeysView));
            put(SpecialButton.FN, new SpecialButtonState(extraKeysView));
        }};
    }



    /**
     * Reload this instance of {@link ExtraKeysView} with the info passed in {@code extraKeysInfo}.
     *
     * @param extraKeysInfo The {@link ExtraKeysInfo} that defines the necessary info for the extra keys.
     */
    @SuppressLint("ClickableViewAccessibility")
    public void reload(ExtraKeysInfo extraKeysInfo) {
        if (extraKeysInfo == null)
            return;

        stopScheduledExecutors();
        dismissPopup();
        mPopupButtons.clear();

        for(SpecialButtonState state : mSpecialButtons.values())
            state.buttons.clear();

        removeAllViews();
        mButtonTextSizeSp = 0f;
        measuredCellWidth = 0;

        ExtraKeyButton[][] buttons = configuredButtons = extraKeysInfo.getMatrix();
        setRowCount(UNDEFINED);
        setColumnCount(UNDEFINED);

        setRowCount(buttons.length);
        setColumnCount(maximumLength(buttons));

        Set<String> availableModifiers = new HashSet<>();
        for (int row = 0; row < buttons.length; row++) {
            for (int col = 0; col < buttons[row].length; col++) {
                final ExtraKeyButton buttonInfo = buttons[row][col];
                if (isSpecialButton(buttonInfo)) availableModifiers.add(buttonInfo.getKey());
                ExtraKeyButton popup = buttonInfo.getPopup();
                if (popup != null && isSpecialButton(popup)) availableModifiers.add(popup.getKey());

                MaterialButton button;
                if (isSpecialButton(buttonInfo)) {
                    button = createSpecialButton(buttonInfo.getKey(), true);
                    if (button == null) return;
                } else {
                    button = new KeyButton();
                }

                button.setText(buttonInfo.getDisplay());
                button.setTextColor(mButtonTextColor);
                button.setAllCaps(mButtonTextAllCaps);
                button.setPadding(0, 0, 0, 0);
                if (mButtonTextSizeSp <= 0f) {
                    mButtonTextSizeSp = TypedValueCompat.pxToSp(button.getTextSize(), getResources().getDisplayMetrics());
                }
                if (adaptiveRows) {
                    int icon = 0;
                    int description = 0;
                    if (ExtraKeysConstants.ACTION_DRAWER.equals(buttonInfo.getKey()) && !buttonInfo.hasCustomDisplay()) {
                        icon = R.drawable.ic_extra_sessions;
                        description = R.string.extra_sessions;
                    } else if (ExtraKeysConstants.ACTION_KEYBOARD.equals(buttonInfo.getKey()) && !buttonInfo.hasCustomDisplay()) {
                        icon = R.drawable.ic_extra_keyboard;
                        description = R.string.extra_keyboard;
                    } else if (ExtraKeysConstants.ACTION_NEW_SESSION.equals(buttonInfo.getKey()) && !buttonInfo.hasCustomDisplay()) {
                        icon = R.drawable.ic_extra_new_session;
                        description = R.string.extra_new_session;
                    } else if (buttonInfo.isMacro() && "CTRL ALT DOWN".equals(buttonInfo.getKey())) {
                        description = R.string.extra_next_session;
                    }
                    if (icon != 0) {
                        button.setText("");
                        button.setIconResource(icon);
                        button.setIconSize(Math.round(24 * getResources().getDisplayMetrics().density));
                        button.setIconPadding(0);
                        button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
                        button.setIconTint(android.content.res.ColorStateList.valueOf(mButtonTextColor));
                    }
                    if (description != 0) {
                        button.setContentDescription(getContext().getString(description));
                        androidx.appcompat.widget.TooltipCompat.setTooltipText(button, getContext().getString(description));
                    }
                }
                if (popup != null) {
                    mPopupButtons.add(button);
                    ViewCompat.addAccessibilityAction(button, popup.getDisplay(), (v, args) -> {
                        performExtraKeyButtonHapticFeedback(v, popup, button);
                        onAnyExtraKeyButtonClick(v, popup, button);
                        return true;
                    });
                }

                button.setOnClickListener(view -> {
                    performExtraKeyButtonHapticFeedback(view, buttonInfo, button);
                    onAnyExtraKeyButtonClick(view, buttonInfo, button);
                });

                button.setOnTouchListener((view, event) -> {
                    final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    final int actionMasked = event.getActionMasked();
                    final int actionIndex = event.getActionIndex();
                    switch (actionMasked) {
                        case MotionEvent.ACTION_DOWN: {
                            ExtraKeyPress previous = mActivePresses.get(view);
                            if (previous != null) previous.reset();
                            ExtraKeyPress press = previous != null ? previous : new ExtraKeyPress();
                            press.pointerId = event.getPointerId(actionIndex);
                            press.downX = event.getX(actionIndex);
                            press.downY = event.getY(actionIndex);
                            press.handled = false;
                            press.cancelled = false;
                            mActivePresses.put(view, press);
                            view.setBackgroundColor(mButtonActiveBackgroundColor);
                            // Release or cancellation ends this press's pending work.
                            startScheduledExecutors(view, buttonInfo, button);
                            return true;
                        }

                        case MotionEvent.ACTION_POINTER_DOWN:
                            return true;

                        case MotionEvent.ACTION_MOVE: {
                            ExtraKeyPress press = mActivePresses.get(view);
                            if (press == null) return true;
                            int pointerIndex = event.findPointerIndex(press.pointerId);
                            if (pointerIndex < 0) return true;
                            float x = event.getX(pointerIndex);
                            float y = event.getY(pointerIndex);
                            float dx = x - press.downX;
                            float dy = y - press.downY;
                            boolean outsideHoriz = x < -slop || x > view.getWidth() + slop;
                            boolean belowBottom = y > view.getHeight() + slop;
                            boolean hasOwnPopup = mPopupWindow != null && mPopupOwnerView == view;
                            if (buttonInfo.getPopup() != null) {
                                // Show popup only on intentional upward swipe past touch slop.
                                if (!hasOwnPopup && !press.cancelled &&
                                    y < 0 && dy < -slop && -dy > Math.abs(dx) && !outsideHoriz) {
                                    stopScheduledExecutorsForView(view);
                                    view.setBackgroundColor(mButtonBackgroundColor);
                                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                                    showPopup(view, buttonInfo.getPopup());
                                    hasOwnPopup = mPopupWindow != null && mPopupOwnerView == view;
                                }
                                if (hasOwnPopup && (y > slop || outsideHoriz)) {
                                    view.setBackgroundColor(outsideHoriz ? mButtonBackgroundColor : mButtonActiveBackgroundColor);
                                    if (outsideHoriz) press.cancelled = true;
                                    dismissPopup();
                                    hasOwnPopup = false;
                                }
                            }
                            if (!hasOwnPopup && !press.cancelled &&
                                (outsideHoriz || belowBottom || (buttonInfo.getPopup() == null && y < -slop))) {
                                press.cancelled = true;
                                stopScheduledExecutorsForView(view);
                                view.setBackgroundColor(mButtonBackgroundColor);
                            }
                            return true;
                        }

                        case MotionEvent.ACTION_CANCEL: {
                            ExtraKeyPress press = mActivePresses.remove(view);
                            if (press != null) press.reset();
                            view.setBackgroundColor(mButtonBackgroundColor);
                            if (mPopupOwnerView == view) dismissPopup();
                            return true;
                        }

                        case MotionEvent.ACTION_POINTER_UP: {
                            ExtraKeyPress press = mActivePresses.get(view);
                            if (press == null || event.getPointerId(actionIndex) != press.pointerId) return true;
                            finishPressUp(view, buttonInfo, button, press);
                            return true;
                        }

                        case MotionEvent.ACTION_UP: {
                            ExtraKeyPress press = mActivePresses.get(view);
                            if (press == null) {
                                view.setBackgroundColor(mButtonBackgroundColor);
                                return true;
                            }
                            finishPressUp(view, buttonInfo, button, press);
                            return true;
                        }

                        default:
                            return true;
                    }
                });

                LayoutParams param = new GridLayout.LayoutParams();
                param.width = 0;
                param.height = 0;
                param.setMargins(0, 0, 0, 0);
                param.columnSpec = GridLayout.spec(col, GridLayout.FILL, 1.f);
                param.rowSpec = GridLayout.spec(row, GridLayout.FILL, 1.f);
                button.setLayoutParams(param);

                addView(button);
            }
        }
        for (Map.Entry<SpecialButton, SpecialButtonState> entry : mSpecialButtons.entrySet()) {
            if (!availableModifiers.contains(entry.getKey().getKey())) entry.getValue().markUncreated();
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (mPopupButtons.isEmpty()) return;
        float density = getResources().getDisplayMetrics().density;
        float radius = 2f * density;
        float inset = 6f * density;
        mPopupIndicatorPaint.setColor((mButtonTextColor & 0x00FFFFFF) | 0x73000000);
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() != VISIBLE || !mPopupButtons.contains(child)) continue;
            canvas.drawCircle(child.getRight() - inset, child.getTop() + inset, radius, mPopupIndicatorPaint);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopScheduledExecutors();
        dismissPopup();
        super.onDetachedFromWindow();
    }


    public void setAdaptiveRows(boolean adaptive) {
        adaptiveRows = adaptive;
        applyRowLayout();
        requestLayout();
    }

    /** Refresh density-dependent icon sizing and relayout in place without recreating buttons or dismissing popups. */
    public void refreshForConfiguration() {
        measuredCellWidth = 0;
        int iconSize = Math.round(24 * getResources().getDisplayMetrics().density);
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof MaterialButton) {
                MaterialButton button = (MaterialButton) child;
                if (button.getIcon() != null) button.setIconSize(iconSize);
                if (mButtonTextSizeSp > 0f) button.setTextSize(TypedValue.COMPLEX_UNIT_SP, mButtonTextSizeSp);
            }
        }
        applyRowLayout();
        requestLayout();
        invalidate();
    }

    /** Compact multi-row adaptive controls into one scrollable row when vertical space is tight. */
    public void setCompactSingleRow(boolean compact) {
        if (compactSingleRow == compact) return;
        compactSingleRow = compact;
        applyRowLayout();
    }

    private boolean isCompactSingleRowActive() {
        return compactSingleRow && adaptiveRows && configuredButtons != null && configuredButtons.length > 1;
    }

    private void applyRowLayout() {
        if (configuredButtons == null || getChildCount() == 0) return;
        boolean singleRow = isCompactSingleRowActive();
        int targetRows = singleRow ? 1 : configuredButtons.length;
        int targetCols = singleRow ? getChildCount() : maximumLength(configuredButtons);
        if (getRowCount() == targetRows && getColumnCount() == targetCols) return;
        stopScheduledExecutors();
        if (mPopupWindow != null) dismissPopup();
        if (singleRow) {
            setColumnCount(Math.max(getColumnCount(), targetCols));
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                LayoutParams lp = (LayoutParams) child.getLayoutParams();
                lp.rowSpec = GridLayout.spec(0, GridLayout.FILL, 1.f);
                lp.columnSpec = GridLayout.spec(i, GridLayout.FILL, 1.f);
                child.setLayoutParams(lp);
            }
            setRowCount(1);
            setColumnCount(targetCols);
        } else {
            setRowCount(targetRows);
            setColumnCount(Math.max(getColumnCount(), targetCols));
            int index = 0;
            for (int row = 0; row < configuredButtons.length; row++) {
                for (int col = 0; col < configuredButtons[row].length && index < getChildCount(); col++) {
                    View child = getChildAt(index++);
                    LayoutParams lp = (LayoutParams) child.getLayoutParams();
                    lp.rowSpec = GridLayout.spec(row, GridLayout.FILL, 1.f);
                    lp.columnSpec = GridLayout.spec(col, GridLayout.FILL, 1.f);
                    child.setLayoutParams(lp);
                }
            }
            setColumnCount(targetCols);
        }
    }

    /** Geometry-only layout passes can reuse the cluster's widest transformed label. */
    private final class KeyButton extends MaterialButton {
        KeyButton() {
            super(ExtraKeysView.this.getContext(), null, android.R.attr.buttonBarButtonStyle);
        }

        @Override protected void onTextChanged(CharSequence text, int start, int before, int count) {
            super.onTextChanged(text, start, before, count);
            measuredCellWidth = 0;
        }

        @Override public void setTextSize(int unit, float size) {
            super.setTextSize(unit, size);
            measuredCellWidth = 0;
        }

        @Override public void setTypeface(Typeface typeface) {
            super.setTypeface(typeface);
            measuredCellWidth = 0;
        }
    }

    private int measureCellWidth() {
        float density = getResources().getDisplayMetrics().density;
        float cellWidth = 48 * density;
        for (int i = 0; i < getChildCount(); i++) {
            MaterialButton button = (MaterialButton) getChildAt(i);
            CharSequence label = button.getTransformationMethod() == null ? button.getText()
                : button.getTransformationMethod().getTransformation(button.getText(), button);
            cellWidth = Math.max(cellWidth, button.getPaint().measureText(label.toString()) + 16 * density);
        }
        return (int) Math.ceil(cellWidth);
    }

    /** Keep the default controls in a compact right-hand cluster without moving keys between rows. */
    public void fitRows(int width) {
        if (configuredButtons == null) return;
        applyRowLayout();
        if (measuredCellWidth == 0) measuredCellWidth = measureCellWidth();
        int clusterWidth = measuredCellWidth * getColumnCount();
        int minimum = Math.max(width, clusterWidth);
        if (getMinimumWidth() != minimum) setMinimumWidth(minimum);
        int left = adaptiveRows ? Math.max(0, width - clusterWidth) : 0;
        if (getPaddingLeft() != left) {
            stopScheduledExecutors();
            if (mPopupWindow != null) dismissPopup();
            setPadding(left, 0, 0, 0);
        }
    }

    public void onExtraKeyButtonClick(View view, ExtraKeyButton buttonInfo, MaterialButton button) {
        if (mExtraKeysViewClient != null)
            mExtraKeysViewClient.onExtraKeyButtonClick(view, buttonInfo, button);
    }

    public void performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton buttonInfo, MaterialButton button) {
        if (mExtraKeysViewClient != null) {
            // If client handled the feedback, then just return
            if (mExtraKeysViewClient.performExtraKeyButtonHapticFeedback(view, buttonInfo, button))
                return;
        }

        if (Settings.System.getInt(getContext().getContentResolver(),
            Settings.System.HAPTIC_FEEDBACK_ENABLED, 0) != 0) {
            button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }
    }



    private void finishPressUp(View view, ExtraKeyButton buttonInfo, MaterialButton button, ExtraKeyPress press) {
        mActivePresses.remove(view);
        boolean wasHandled = press.handled;
        boolean wasCancelled = press.cancelled;
        press.reset();
        view.setBackgroundColor(mButtonBackgroundColor);
        boolean hasOwnPopup = mPopupWindow != null && mPopupOwnerView == view;
        // If ACTION_UP was not from a repetitive/long-held key or was with a key with a popup button
        if (!wasHandled || hasOwnPopup) {
            // Trigger popup button click if swipe up complete
            if (hasOwnPopup) {
                dismissPopup();
                if (buttonInfo.getPopup() != null) {
                    performExtraKeyButtonHapticFeedback(view, buttonInfo.getPopup(), button);
                    onAnyExtraKeyButtonClick(view, buttonInfo.getPopup(), button);
                }
            } else if (!wasCancelled) {
                view.performClick();
            }
        }
    }

    private void stopScheduledExecutorsForView(View view) {
        if (view == null) return;
        ExtraKeyPress press = mActivePresses.get(view);
        if (press != null) press.cancel();
    }

    public void onAnyExtraKeyButtonClick(View view, @NonNull ExtraKeyButton buttonInfo, MaterialButton button) {
        if (isSpecialButton(buttonInfo)) {
            View keyView = view != null ? view : button;
            ExtraKeyPress press = keyView != null ? mActivePresses.get(keyView) : null;
            if (press != null && press.handled) return;
            SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonInfo.getKey()));
            if (state == null) return;

            state.toggle();
        } else {
            onExtraKeyButtonClick(view, buttonInfo, button);
        }
    }


    public void startScheduledExecutors(View view, ExtraKeyButton buttonInfo, MaterialButton button) {
        View keyView = view != null ? view : button;
        ExtraKeyPress press = keyView != null ? mActivePresses.get(keyView) : null;
        if (press == null) {
            press = new ExtraKeyPress();
            if (keyView != null) mActivePresses.put(keyView, press);
        } else {
            press.cancel();
        }
        press.handled = false;
        final ExtraKeyPress activePress = press;
        if (mRepetitiveKeys.contains(buttonInfo.getKey())) {
            // Auto repeat key if long pressed until ACTION_UP stops it.
            activePress.repeat = new Runnable() {
                @Override
                public void run() {
                    activePress.handled = true;
                    onExtraKeyButtonClick(view, buttonInfo, button);
                    // A client callback can reload the keys or end this press.
                    if (activePress.repeat == this)
                        mHandler.postDelayed(this, mLongPressRepeatDelay);
                }
            };
            mHandler.postDelayed(activePress.repeat, mLongPressTimeout);
        } else if (isSpecialButton(buttonInfo)) {
            // Lock the key if long pressed by running SpecialButtonsLongHoldRunnable after
            // waiting for mLongPressTimeout milliseconds. If user does not long press, then the
            // ACTION_UP triggered will cancel the runnable before it has a chance to run.
            SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonInfo.getKey()));
            if (state == null) return;
            activePress.hold = new SpecialButtonsLongHoldRunnable(state, activePress);
            mHandler.postDelayed(activePress.hold, mLongPressTimeout);
        }
    }

    public void stopScheduledExecutors() {
        for (Map.Entry<View, ExtraKeyPress> entry : mActivePresses.entrySet()) {
            entry.getValue().reset();
            View v = entry.getKey();
            if (v != null) v.setBackgroundColor(mButtonBackgroundColor);
        }
        mActivePresses.clear();
    }

    public class SpecialButtonsLongHoldRunnable implements Runnable {
        public final SpecialButtonState mState;
        @Nullable
        private final ExtraKeyPress mPress;

        public SpecialButtonsLongHoldRunnable(SpecialButtonState state) {
            this(state, null);
        }

        private SpecialButtonsLongHoldRunnable(SpecialButtonState state, @Nullable ExtraKeyPress press) {
            mState = state;
            mPress = press;
        }

        public void run() {
            mState.longHold();
            if (mPress != null) mPress.handled = true;
        }
    }



    void showPopup(View view, ExtraKeyButton extraButton) {
        if (mPopupWindow != null) dismissPopup();
        int width = view.getMeasuredWidth();
        int height = view.getMeasuredHeight();
        MaterialButton button;
        if (isSpecialButton(extraButton)) {
            button = createSpecialButton(extraButton.getKey(), false);
            if (button == null) return;
        } else {
            button = new MaterialButton(getContext(), null, android.R.attr.buttonBarButtonStyle);
            button.setTextColor(mButtonTextColor);
        }
        button.setText(extraButton.getDisplay());
        button.setAllCaps(mButtonTextAllCaps);
        button.setPadding(0, 0, 0, 0);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setWidth(width);
        button.setHeight(height);
        button.setBackgroundColor(mButtonActiveBackgroundColor);
        mPopupOwnerView = view;
        mPopupWindow = new PopupWindow(this);
        mPopupWindow.setWidth(LayoutParams.WRAP_CONTENT);
        mPopupWindow.setHeight(LayoutParams.WRAP_CONTENT);
        mPopupWindow.setContentView(button);
        mPopupWindow.setOutsideTouchable(true);
        mPopupWindow.setFocusable(false);
        mPopupWindow.setOnDismissListener(() -> {
            mPopupWindow = null;
            mPopupOwnerView = null;
        });
        mPopupWindow.showAsDropDown(view, 0, -2 * height);
    }

    public void dismissPopup() {
        PopupWindow popup = mPopupWindow;
        mPopupWindow = null;
        mPopupOwnerView = null;
        if (popup != null) popup.dismiss();
    }



    /** Check whether a {@link ExtraKeyButton} is a {@link SpecialButton}. */
    public boolean isSpecialButton(ExtraKeyButton button) {
        return mSpecialButtonsKeys.contains(button.getKey());
    }

    /**
     * Read whether {@link SpecialButton} registered in {@link #mSpecialButtons} is active or not.
     *
     * @param specialButton The {@link SpecialButton} to read.
     * @param autoSetInActive Set to {@code true} if {@link SpecialButtonState#isActive} should be
     *                        set {@code false} if button is not locked.
     * @return Returns {@code null} if button does not exist in {@link #mSpecialButtons}. If button
     *         exists, then returns {@code true} if the button is created in {@link ExtraKeysView}
     *         and is active, otherwise {@code false}.
     */
    @Nullable
    public Boolean readSpecialButton(SpecialButton specialButton, boolean autoSetInActive) {
        SpecialButtonState state = mSpecialButtons.get(specialButton);
        if (state == null) return null;

        if (!state.isCreated() || !state.isActive())
            return false;

        // Disable active state only if not locked
        state.releaseAfterRead(autoSetInActive);

        return true;
    }

    public MaterialButton createSpecialButton(String buttonKey, boolean needUpdate) {
        SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonKey));
        if (state == null) return null;
        state.markCreated();
        MaterialButton button = needUpdate ? new KeyButton()
            : new MaterialButton(getContext(), null, android.R.attr.buttonBarButtonStyle);
        button.setTextColor(state.isActive() ? mButtonActiveTextColor : mButtonTextColor);
        if (needUpdate) {
            state.buttons.add(button);
        }
        return button;
    }



    /**
     * General util function to compute the longest column length in a matrix.
     */
    public static int maximumLength(Object[][] matrix) {
        int m = 0;
        for (Object[] row : matrix)
            m = Math.max(m, row.length);
        return m;
    }

}
