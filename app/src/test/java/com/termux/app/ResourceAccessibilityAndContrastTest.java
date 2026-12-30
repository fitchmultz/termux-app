package com.termux.app;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.terminal.TestActivities;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.Locale;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, qualifiers = "w344dp-h740dp-mdpi")
public class ResourceAccessibilityAndContrastTest {

    private static final double WCAG_AA_NORMAL_TEXT = 4.5;
    private static final int DARK_SURFACE_PRIMARY = 0xFF121212;
    private static final int DARK_SURFACE_ELEVATED = 0xFF212121;

    @Rule public final TestActivities activities = new TestActivities();

    private TermuxActivity inflateActivity() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        return activity;
    }

    @Test
    public void drawerAllowsDescendantKeyboardFocusAndListViewOwnsChoiceModeAndDivider() {
        TermuxActivity activity = inflateActivity();
        LinearLayout drawer = activity.findViewById(R.id.terminal_sessions_drawer);
        ListView sessionsList = activity.findViewById(R.id.terminal_sessions_list);

        assertNotEquals(
            "Sessions drawer must not block descendant keyboard focus",
            ViewGroup.FOCUS_BLOCK_DESCENDANTS,
            drawer.getDescendantFocusability());
        assertEquals(AbsListView.CHOICE_MODE_SINGLE, sessionsList.getChoiceMode());
        // AOSP ListView leaves mDividerHeight at ColorDrawable.getIntrinsicHeight() (-1) when dividerHeight="0dp".
        assertTrue(
            "Sessions list divider height must not reserve positive space (was " + sessionsList.getDividerHeight() + ")",
            sessionsList.getDividerHeight() <= 0);
        assertTrue(
            "Sessions list divider must be transparent",
            sessionsList.getDivider() instanceof ColorDrawable
                && ((ColorDrawable) sessionsList.getDivider()).getColor() == Color.TRANSPARENT);
    }

    @Test
    public void sessionListItemWrapsUpToTwoLinesWithEndEllipsizeAndMinHeight() {
        Context context = new ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        ListView parent = new ListView(context);
        TextView item = (TextView) LayoutInflater.from(context)
            .inflate(R.layout.item_terminal_sessions_list, parent, false);

        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, item.getLayoutParams().height);
        assertTrue("Session row must preserve listPreferredItemHeight minimum", item.getMinimumHeight() > 0);
        assertEquals(2, item.getMaxLines());
        assertEquals(TextUtils.TruncateAt.END, item.getEllipsize());
    }

    @Test
    public void toolbarAndEvidenceInputsProvideHintDisableAutofillAndDisableSuggestions() {
        Context context = new ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_TermuxActivity_DayNight_NoActionBar);

        EditText legacyInput = (EditText) LayoutInflater.from(context)
            .inflate(R.layout.view_terminal_toolbar_text_input, null);
        assertNotNull("Legacy toolbar input must have a hint", legacyInput.getHint());
        assertTrue("Legacy toolbar input hint must not be empty", legacyInput.getHint().length() > 0);
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, legacyInput.getImportantForAutofill());
        assertNotEquals(
            "Legacy toolbar input must disable suggestions for shell commands",
            0,
            legacyInput.getInputType() & InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        View dockRoot = LayoutInflater.from(context).inflate(R.layout.view_evidence_dock, null);
        EditText evidenceInput = dockRoot.findViewById(R.id.terminal_toolbar_stacked_text_input);
        int inputType = evidenceInput.getInputType();
        assertNotEquals("Evidence input must remain multiline", 0, inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        assertNotEquals("Evidence input must disable suggestions", 0, inputType & InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        assertEquals(
            "Evidence input must not auto-capitalize shell commands",
            0,
            inputType & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    }

    @Test
    public void composeToggleAccessibleNameIncludesVisibleLabel() {
        TermuxActivity activity = inflateActivity();
        TextView compose = activity.findViewById(R.id.evidence_dock_toggle);
        String visible = compose.getText().toString();
        CharSequence description = compose.getContentDescription();
        String accessibleName = description != null ? description.toString() : visible;

        assertEquals("Compose", visible);
        assertTrue(
            "WCAG 2.5.3 Label in Name: accessible name '" + accessibleName + "' must contain '" + visible + "'",
            accessibleName.toLowerCase(Locale.ROOT).contains(visible.toLowerCase(Locale.ROOT)));
    }

    @Test
    @Config(qualifiers = "w344dp-h740dp-notnight-mdpi")
    public void evidenceDockActionButtonsFitWithinCoverWidthAndMeetLightContrast() {
        assertEvidenceDockFitsOnCoverScreen();
    }

    @Test
    @Config(qualifiers = "w344dp-h740dp-night-mdpi")
    public void evidenceDockActionButtonsFitWithinCoverWidthAndMeetDarkContrast() {
        assertEvidenceDockFitsOnCoverScreen();
    }

    private void assertEvidenceDockFitsOnCoverScreen() {
        TermuxActivity activity = inflateActivity();
        activity.findViewById(R.id.terminal_toolbar_container).setVisibility(View.VISIBLE);
        activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row).setVisibility(View.VISIBLE);

        View root = activity.findViewById(R.id.activity_termux_root_view);
        root.measure(
            View.MeasureSpec.makeMeasureSpec(344, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(740, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 344, 740);

        HorizontalScrollView scroll = activity.findViewById(R.id.evidence_actions_scroll);
        LinearLayout actions = activity.findViewById(R.id.evidence_actions);
        int surfaceBg = ContextCompat.getColor(activity, R.color.fold_chrome_surface);

        assertTrue("Actions scroll container must have positive width", scroll.getWidth() > 0);
        assertTrue(
            "All 4 Evidence Dock actions (" + actions.getWidth() + "px) must fit within cover width ("
                + scroll.getWidth() + "px) without horizontal overflow",
            actions.getWidth() <= scroll.getWidth());

        for (int id : new int[]{
            R.id.evidence_add_files, R.id.evidence_insert, R.id.evidence_send, R.id.evidence_more
        }) {
            TextView button = activity.findViewById(id);
            assertTrue("Button " + button.getText() + " width >= 48dp", button.getWidth() >= 48);
            assertTrue("Button " + button.getText() + " height >= 48dp", button.getHeight() >= 48);
            assertTrue(
                "Button " + button.getText() + " right (" + button.getRight() + ") must stay inside cover viewport ("
                    + scroll.getWidth() + ")",
                button.getRight() <= scroll.getWidth());
            assertTrue(
                "Button " + button.getText() + " must meet WCAG AA contrast on dock surface",
                ColorUtils.calculateContrast(button.getCurrentTextColor(), surfaceBg) >= WCAG_AA_NORMAL_TEXT);
        }
    }

    @Test
    @Config(qualifiers = "notnight")
    public void sharedDialogAndErrorLinkColorsMeetWcagAaInDayMode() {
        Context context = RuntimeEnvironment.getApplication();
        int red800 = ContextCompat.getColor(context, com.termux.shared.R.color.red_800);
        int redErrorLink = ContextCompat.getColor(context, com.termux.shared.R.color.red_error_link);
        int blueLinkDark = ContextCompat.getColor(context, com.termux.shared.R.color.blue_link_dark);

        assertTrue(
            "red_error_link on white must meet WCAG AA (>= 4.5:1)",
            ColorUtils.calculateContrast(redErrorLink, Color.WHITE) >= WCAG_AA_NORMAL_TEXT);
        assertTrue(
            "red_800 dialog title background with white text must meet WCAG AA (>= 4.5:1)",
            ColorUtils.calculateContrast(Color.WHITE, red800) >= WCAG_AA_NORMAL_TEXT);

        // R17-10: BaseDialog.Message.Text.Dark link color
        TypedArray darkTextAttrs = context.obtainStyledAttributes(
            com.termux.shared.R.style.BaseDialog_Message_Text_Dark, new int[]{android.R.attr.textColorLink});
        try {
            int linkColor = darkTextAttrs.getColor(0, Color.TRANSPARENT);
            assertEquals(blueLinkDark, linkColor);
            assertTrue(
                "Dark dialog link must meet WCAG AA on #121212",
                ColorUtils.calculateContrast(linkColor, DARK_SURFACE_PRIMARY) >= WCAG_AA_NORMAL_TEXT);
            assertTrue(
                "Dark dialog link must meet WCAG AA on #212121",
                ColorUtils.calculateContrast(linkColor, DARK_SURFACE_ELEVATED) >= WCAG_AA_NORMAL_TEXT);
        } finally {
            darkTextAttrs.recycle();
        }

        // R17-11: BaseDialog.Title.Panel background and MaterialAlertDialog title text contrast (day mode)
        TypedArray titlePanelAttrs = context.obtainStyledAttributes(
            com.termux.shared.R.style.BaseDialog_Title_Panel, new int[]{android.R.attr.background});
        try {
            assertEquals(red800, titlePanelAttrs.getColor(0, Color.TRANSPARENT));
        } finally {
            titlePanelAttrs.recycle();
        }
        assertMaterialAlertDialogTitleContrast(context, red800);

        // R17-11: ThemeOverlay.BaseDialog.Light colorPrimary
        Context dialogTheme = new ContextThemeWrapper(context, com.termux.shared.R.style.ThemeOverlay_BaseDialog_Light);
        TypedValue tv = new TypedValue();
        assertTrue(dialogTheme.getTheme().resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true));
        int primary = tv.resourceId != 0 ? ContextCompat.getColor(dialogTheme, tv.resourceId) : tv.data;
        assertEquals(red800, primary);

        // R17-11: dialog_show_message header background (inflated under standalone dialog theme)
        Context messageDialogContext = new ContextThemeWrapper(
            context, com.termux.shared.R.style.Theme_MessageDialog_DayNight);
        View dialogView = LayoutInflater.from(messageDialogContext)
            .inflate(com.termux.shared.R.layout.dialog_show_message, null);
        View titleContainer = (View) dialogView.findViewById(com.termux.shared.R.id.dialog_title).getParent();
        assertTrue(titleContainer.getBackground() instanceof ColorDrawable);
        assertEquals(red800, ((ColorDrawable) titleContainer.getBackground()).getColor());
    }

    @Test
    @Config(qualifiers = "night")
    public void sharedErrorLinkAndDialogTitleColorsMeetWcagAaInNightMode() {
        Context context = RuntimeEnvironment.getApplication();
        int red800 = ContextCompat.getColor(context, com.termux.shared.R.color.red_800);
        int redErrorLinkNight = ContextCompat.getColor(context, com.termux.shared.R.color.red_error_link);
        assertTrue(
            "Night red_error_link must meet WCAG AA on #121212",
            ColorUtils.calculateContrast(redErrorLinkNight, DARK_SURFACE_PRIMARY) >= WCAG_AA_NORMAL_TEXT);
        assertTrue(
            "Night red_error_link must meet WCAG AA on #212121",
            ColorUtils.calculateContrast(redErrorLinkNight, DARK_SURFACE_ELEVATED) >= WCAG_AA_NORMAL_TEXT);
        assertMaterialAlertDialogTitleContrast(context, red800);
    }

    private static void assertMaterialAlertDialogTitleContrast(Context baseContext, int expectedPanelBg) {
        Context themed = new ContextThemeWrapper(baseContext, R.style.Theme_TermuxApp_DayNight_NoActionBar);
        AlertDialog dialog = new MaterialAlertDialogBuilder(themed)
            .setTitle("Dialog title")
            .setMessage("Dialog body")
            .create();
        dialog.show();
        try {
            TextView titleView = dialog.findViewById(androidx.appcompat.R.id.alertTitle);
            View titlePanel = dialog.findViewById(androidx.appcompat.R.id.title_template);
            assertNotNull("MaterialAlertDialog must inflate alertTitle", titleView);
            assertNotNull("MaterialAlertDialog must inflate title_template", titlePanel);
            assertTrue("MaterialAlertDialog title panel must have ColorDrawable background",
                titlePanel.getBackground() instanceof ColorDrawable);
            int panelBg = ((ColorDrawable) titlePanel.getBackground()).getColor();
            int titleColor = titleView.getCurrentTextColor();
            assertEquals(expectedPanelBg, panelBg);
            assertEquals(Color.WHITE, titleColor);
            assertTrue(
                "MaterialAlertDialog title text must meet WCAG AA (>= 4.5:1) against red_800 panel",
                ColorUtils.calculateContrast(titleColor, panelBg) >= WCAG_AA_NORMAL_TEXT);
        } finally {
            dialog.dismiss();
        }
    }

    @Test
    public void confirmedDeadResourcesAreRemovedAndSharedSettingsIconRemains() {
        Context context = RuntimeEnvironment.getApplication();
        String pkg = context.getPackageName();

        assertEquals(0, context.getResources().getIdentifier("terminal_scroll_shape", "drawable", pkg));
        assertEquals(0, context.getResources().getIdentifier("preference_markdown_text", "layout", pkg));
        assertEquals(0, context.getResources().getIdentifier("ic_info", "drawable", pkg));
        assertEquals(0, context.getResources().getIdentifier("TermuxAlertDialogStyle", "style", pkg));
        assertEquals(0, context.getResources().getIdentifier("ThemeOverlay.MessageDialog.DayNight", "style", pkg));

        assertNotEquals("ic_settings must remain available", 0,
            context.getResources().getIdentifier("ic_settings", "drawable", pkg));
    }
}
