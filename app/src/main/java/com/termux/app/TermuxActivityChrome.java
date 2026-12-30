package com.termux.app;

import android.content.Intent;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.RelativeLayout;
import com.termux.R;
import com.termux.app.terminal.EvidenceDock;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.app.activities.SettingsActivity;
import com.termux.app.terminal.io.TerminalToolbarViewPager;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.theme.TermuxThemeUtils;
import com.termux.shared.theme.NightMode;
import com.termux.shared.view.ViewUtils;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.viewpager.widget.ViewPager;

/** Owns terminal toolbar state and configures the activity's surrounding controls. */
final class TermuxActivityChrome {
    private static final String ARG_TERMINAL_TOOLBAR_TEXT_INPUT = "terminal_toolbar_text_input";
    private static final String ARG_TERMINAL_TOOLBAR_TEXT_INPUT_VISIBLE = "terminal_toolbar_text_input_visible";

    private final TermuxActivity activity;
    private boolean mUseStackedTerminalToolbarTextInput;
    private String mLegacyToolbarDraft;

    TermuxActivityChrome(TermuxActivity activity) {
        this.activity = activity;
    }

    void setActivityTheme() {
        // Update NightMode.APP_NIGHT_MODE
        TermuxThemeUtils.setAppNightMode(activity.getProperties().getNightMode());

        // Set activity night mode. If NightMode.SYSTEM is set, then android will automatically
        // trigger recreation of activity when uiMode/dark mode configuration is changed so that
        // day or night theme takes affect.
        AppCompatActivityUtils.setNightMode(activity, NightMode.getAppNightMode().getName(), true);
    }

    void configureSystemBars() {
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(activity.getWindow(), activity.getWindow().getDecorView());
        boolean light = !activity.getResources().getConfiguration().isNightModeActive();
        controller.setAppearanceLightStatusBars(light);
        controller.setAppearanceLightNavigationBars(light);
        if (activity.getProperties().isUsingFullScreen()) {
            controller.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars());
        }
    }

    void setMargins() {
        RelativeLayout relativeLayout = activity.findViewById(R.id.activity_termux_root_relative_layout);
        int marginHorizontal = activity.getProperties().getTerminalMarginHorizontal();
        int marginVertical = activity.getProperties().getTerminalMarginVertical();
        ViewUtils.setLayoutMarginsInDp(relativeLayout, marginHorizontal, marginVertical, marginHorizontal, marginVertical);
    }

    void setTerminalToolbarView(Bundle savedInstanceState) {
        activity.mTermuxTerminalExtraKeys = new TermuxTerminalExtraKeys(activity, activity.mTerminalView,
            activity.mTermuxTerminalViewClient, activity.mTermuxTerminalSessionActivityClient);

        final View terminalToolbarContainer = getTerminalToolbarContainer();
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (activity.getPreferences().shouldShowTerminalToolbar()) terminalToolbarContainer.setVisibility(View.VISIBLE);

        mLegacyToolbarDraft = savedInstanceState == null ? null : savedInstanceState.getString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT);
        mUseStackedTerminalToolbarTextInput = activity.getProperties().shouldShowTerminalToolbarTextInput();
        setToolbarInputMode(mUseStackedTerminalToolbarTextInput && savedInstanceState != null &&
            savedInstanceState.getBoolean(ARG_TERMINAL_TOOLBAR_TEXT_INPUT_VISIBLE));
        setTerminalToolbarHeight();
        terminalToolbarViewPager.addOnPageChangeListener(new TerminalToolbarViewPager.OnPageChangeListener(activity, terminalToolbarViewPager));
    }

    private void setToolbarInputMode(boolean showStackedTextInput) {
        ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        View stackedTextInputRow = activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row);
        stackedTextInputRow.setVisibility(showStackedTextInput ? View.VISIBLE : View.GONE);
        getTerminalToolbarContainer().setVisibility(showStackedTextInput || activity.getPreferences().shouldShowTerminalToolbar()
            ? View.VISIBLE : View.GONE);
        terminalToolbarViewPager.setAdapter(new TerminalToolbarViewPager.PageAdapter(
            activity, mUseStackedTerminalToolbarTextInput ? null : mLegacyToolbarDraft,
            mUseStackedTerminalToolbarTextInput));
    }

    private void snapshotLegacyToolbarDraft() {
        EditText legacy = activity.findViewById(R.id.terminal_toolbar_text_input);
        if (legacy != null) mLegacyToolbarDraft = legacy.getText().toString();
    }

    void reloadExtraKeys() {
        activity.mTermuxTerminalExtraKeys = new TermuxTerminalExtraKeys(activity, activity.mTerminalView,
            activity.mTermuxTerminalViewClient, activity.mTermuxTerminalSessionActivityClient);
        if (activity.mExtraKeysView != null) {
            activity.mExtraKeysView.setExtraKeysViewClient(activity.mTermuxTerminalExtraKeys);
            activity.mExtraKeysView.setAdaptiveRows(activity.mTermuxTerminalExtraKeys.isAdaptiveLayout());
            activity.mExtraKeysView.setButtonTextAllCaps(activity.getProperties().shouldExtraKeysTextBeAllCaps());
            activity.mExtraKeysView.reload(activity.mTermuxTerminalExtraKeys.getExtraKeysInfo());
        }
        setTerminalToolbarHeight();
    }

    void setTerminalToolbarHeight() {
        final TerminalToolbarViewPager terminalToolbarViewPager = (TerminalToolbarViewPager) getTerminalToolbarViewPager();
        if (terminalToolbarViewPager == null || activity.mTermuxTerminalExtraKeys == null) return;

        float defaultHeight = getTerminalToolbarDefaultHeight();
        int rowHeight = Math.max(Math.round(defaultHeight),
            Math.round(defaultHeight * activity.getProperties().getTerminalToolbarHeightScaleFactor()));
        terminalToolbarViewPager.setRowHeight(rowHeight, activity.mTermuxTerminalExtraKeys.getExtraKeysInfo() == null
            ? 0 : activity.mTermuxTerminalExtraKeys.getExtraKeysInfo().getMatrix().length);
        ViewGroup.LayoutParams pagerLayoutParams = terminalToolbarViewPager.getLayoutParams();
        int height = terminalToolbarViewPager.getExpandedHeight();
        if (pagerLayoutParams.height != height) {
            pagerLayoutParams.height = height;
            terminalToolbarViewPager.setLayoutParams(pagerLayoutParams);
        }

    }

    void toggleTerminalToolbar(EvidenceDock dock) {
        final View terminalToolbarContainer = getTerminalToolbarContainer();
        if (terminalToolbarContainer == null) return;

        final boolean showNow = activity.getPreferences().toogleShowTerminalToolbar();
        Logger.showToast(activity, (showNow ? activity.getString(R.string.msg_enabling_terminal_toolbar) : activity.getString(R.string.msg_disabling_terminal_toolbar)), true);
        terminalToolbarContainer.setVisibility(showNow ? View.VISIBLE : View.GONE);
        if (!showNow) {
            if (dock != null) dock.saveDraft();
            View stackedTextInputRow = activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row);
            if (stackedTextInputRow != null) stackedTextInputRow.setVisibility(View.GONE);
            if (activity.mTerminalView != null) activity.mTerminalView.requestFocus();
            activity.updateBackCallback();
        } else if (isTerminalToolbarTextInputViewSelected()) {
            // Focus the text input view if just revealed.
            EditText textInputView = getTerminalToolbarTextInputView();
            if (textInputView != null) textInputView.requestFocus();
        }
    }

    void saveTerminalToolbarTextInput(Bundle savedInstanceState) {
        if (savedInstanceState == null) return;

        snapshotLegacyToolbarDraft();
        if (mLegacyToolbarDraft != null) savedInstanceState.putString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT, mLegacyToolbarDraft);
        if (mUseStackedTerminalToolbarTextInput)
            savedInstanceState.putBoolean(ARG_TERMINAL_TOOLBAR_TEXT_INPUT_VISIBLE,
                isEvidenceDockVisible());
    }

    void bindDrawerButtons() {
        ImageButton settingsButton = activity.findViewById(R.id.settings_button);
        settingsButton.setOnClickListener(v -> {
            ActivityUtils.startActivity(activity, new Intent(activity, SettingsActivity.class));
        });

        View newSessionButton = activity.findViewById(R.id.new_session_button);
        newSessionButton.setOnClickListener(v -> activity.mTermuxTerminalSessionActivityClient.addNewSession(false, null));
        newSessionButton.setOnLongClickListener(v -> {
            TextInputDialogUtils.textInput(activity, R.string.title_create_named_session, null,
                R.string.action_create_named_session_confirm, text -> activity.mTermuxTerminalSessionActivityClient.addNewSession(false, text),
                R.string.action_new_session_failsafe, text -> activity.mTermuxTerminalSessionActivityClient.addNewSession(true, text),
                -1, null, null);
            return true;
        });

        activity.findViewById(R.id.toggle_keyboard_button).setOnClickListener(v -> {
            activity.mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
            activity.getDrawer().closeDrawers();
        });

        activity.findViewById(R.id.toggle_keyboard_button).setOnLongClickListener(v -> {
            activity.toggleTerminalToolbar();
            return true;
        });
    }


    View getTerminalToolbarContainer() {
        return activity.findViewById(R.id.terminal_toolbar_container);
    }

    ViewPager getTerminalToolbarViewPager() {
        return activity.findViewById(R.id.terminal_toolbar_view_pager);
    }

    float getTerminalToolbarDefaultHeight() {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 48f, activity.getResources().getDisplayMetrics());
    }

    void toggleTerminalToolbarTextInput(EvidenceDock dock) {
        View stackedTextInputRow = activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row);
        if (stackedTextInputRow == null) return;

        boolean showNow = stackedTextInputRow.getVisibility() != View.VISIBLE;
        stackedTextInputRow.setVisibility(showNow ? View.VISIBLE : View.GONE);
        getTerminalToolbarContainer().setVisibility(showNow || activity.getPreferences().shouldShowTerminalToolbar()
            ? View.VISIBLE : View.GONE);
        if (showNow) {
            if (dock != null) dock.setSession(activity.getCurrentSession());
            EditText textInputView = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
            if (textInputView != null) textInputView.requestFocus();
        } else {
            if (dock != null) dock.saveDraft();
            if (activity.mTerminalView != null) activity.mTerminalView.requestFocus();
        }
        activity.updateBackCallback();
    }

    boolean isEvidenceDockVisible() {
        View container = getTerminalToolbarContainer();
        View stackedTextInputRow = activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row);
        return container != null && container.getVisibility() == View.VISIBLE &&
            stackedTextInputRow != null &&
            stackedTextInputRow.getVisibility() == View.VISIBLE;
    }

    EditText getTerminalToolbarTextInputView() {
        if (mUseStackedTerminalToolbarTextInput || isEvidenceDockVisible())
            return activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        return activity.findViewById(R.id.terminal_toolbar_text_input);
    }

    boolean isTerminalViewSelected() {
        if (getTerminalToolbarViewPager() == null) return true;
        if (isEvidenceDockVisible()) {
            EditText textInputView = getTerminalToolbarTextInputView();
            return textInputView == null || !textInputView.hasFocus();
        }
        return getTerminalToolbarViewPager().getCurrentItem() == 0;
    }

    boolean isTerminalToolbarTextInputViewSelected() {
        if (isEvidenceDockVisible()) {
            EditText textInputView = getTerminalToolbarTextInputView();
            return textInputView != null && textInputView.hasFocus();
        }
        return getTerminalToolbarViewPager().getCurrentItem() == 1;
    }


    void reloadToolbarInputMode(boolean recreateActivity, EvidenceDock dock) {
        boolean useStackedInput = activity.getProperties().shouldShowTerminalToolbarTextInput();
        if (recreateActivity || useStackedInput == mUseStackedTerminalToolbarTextInput) return;

        snapshotLegacyToolbarDraft();
        dock.saveDraft();
        boolean inputOpen = isEvidenceDockVisible() || getTerminalToolbarViewPager().getCurrentItem() == 1;
        mUseStackedTerminalToolbarTextInput = useStackedInput;
        setToolbarInputMode(useStackedInput && inputOpen);
        if (!useStackedInput && inputOpen) activity.mTerminalView.requestFocus();
    }
}
