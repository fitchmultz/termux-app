package com.termux.app;

import android.content.Intent;
import android.view.ContextMenu;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import com.termux.R;
import com.termux.app.terminal.TerminalPaneLayout;
import com.termux.app.terminal.EvidenceDock;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.data.DataUtils;
import com.termux.app.activities.HelpActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.interact.ShareUtils;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.util.function.Consumer;

/** Keeps context-menu actions tied to the pane and session that opened the menu. */
final class TermuxActivityContextMenu {
    private static final int CONTEXT_MENU_SELECT_URL_ID = 0;
    private static final int CONTEXT_MENU_SHARE_TRANSCRIPT_ID = 1;
    private static final int CONTEXT_MENU_SHARE_SELECTED_TEXT = 10;
    private static final int CONTEXT_MENU_STAGE_EVIDENCE = 12;
    private static final int CONTEXT_MENU_PASTE_ID = 13;
    private static final int CONTEXT_MENU_AUTOFILL_USERNAME = 11;
    private static final int CONTEXT_MENU_AUTOFILL_PASSWORD = 2;
    private static final int CONTEXT_MENU_RESET_TERMINAL_ID = 3;
    private static final int CONTEXT_MENU_KILL_PROCESS_ID = 4;
    private static final int CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON = 6;
    private static final int CONTEXT_MENU_HELP_ID = 7;
    private static final int CONTEXT_MENU_SETTINGS_ID = 8;
    private static final int CONTEXT_MENU_REPORT_ID = 9;


    private final TermuxActivity activity;
    private TerminalView mContextMenuTerminal;
    private TerminalSession mContextMenuSession;
    private String mContextMenuSelection;

    TermuxActivityContextMenu(TermuxActivity activity) {
        this.activity = activity;
    }

    void populate(ContextMenu menu, View v, TerminalPaneLayout panes) {
        mContextMenuTerminal = v instanceof TerminalView terminal ? terminal : activity.mTerminalView;
        mContextMenuSession = mContextMenuTerminal.getCurrentSession();
        mContextMenuSelection = mContextMenuTerminal.getStoredSelectedText();
        panes.activate(mContextMenuTerminal);
        TerminalSession currentSession = mContextMenuSession;
        if (currentSession == null) return;

        boolean autoFillEnabled = mContextMenuTerminal.isAutoFillEnabled();

        menu.add(Menu.NONE, CONTEXT_MENU_SELECT_URL_ID, Menu.NONE, R.string.action_select_url);
        menu.add(Menu.NONE, CONTEXT_MENU_PASTE_ID, Menu.NONE, R.string.action_paste);
        menu.add(Menu.NONE, CONTEXT_MENU_SHARE_TRANSCRIPT_ID, Menu.NONE, R.string.action_share_transcript);
        if (!DataUtils.isNullOrEmpty(mContextMenuSelection)) {
            menu.add(Menu.NONE, CONTEXT_MENU_SHARE_SELECTED_TEXT, Menu.NONE, R.string.action_share_selected_text);
            menu.add(Menu.NONE, CONTEXT_MENU_STAGE_EVIDENCE, Menu.NONE, R.string.evidence_selection);
        }
        if (autoFillEnabled) {
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_USERNAME, Menu.NONE, R.string.action_autofill_username);
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_PASSWORD, Menu.NONE, R.string.action_autofill_password);
        }
        menu.add(Menu.NONE, CONTEXT_MENU_RESET_TERMINAL_ID, Menu.NONE, R.string.action_reset_terminal);
        menu.add(Menu.NONE, CONTEXT_MENU_KILL_PROCESS_ID, Menu.NONE, activity.getResources().getString(R.string.action_kill_process, currentSession.getPid())).setEnabled(currentSession.isRunning());
        menu.add(Menu.NONE, CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON, Menu.NONE, R.string.action_toggle_keep_screen_on).setCheckable(true).setChecked(activity.getPreferences().shouldKeepScreenOn());
        menu.add(Menu.NONE, CONTEXT_MENU_HELP_ID, Menu.NONE, R.string.action_open_help);
        menu.add(Menu.NONE, CONTEXT_MENU_SETTINGS_ID, Menu.NONE, R.string.action_open_settings);
        menu.add(Menu.NONE, CONTEXT_MENU_REPORT_ID, Menu.NONE, R.string.action_report_issue);
    }

    boolean select(MenuItem item, TerminalPaneLayout panes, EvidenceDock dock,
                   Consumer<TerminalView> onAutofillRequested, Runnable toggleKeepScreenOn) {
        TerminalSession session = mContextMenuSession;

        switch (item.getItemId()) {
            case CONTEXT_MENU_SELECT_URL_ID:
                if (activateContextMenuSession(panes)) activity.mTermuxTerminalViewClient.showUrlSelection();
                return true;
            case CONTEXT_MENU_PASTE_ID:
                if (activateContextMenuSession(panes)) activity.mTermuxTerminalViewClient.doPaste();
                return true;
            case CONTEXT_MENU_SHARE_TRANSCRIPT_ID:
                if (activateContextMenuSession(panes)) activity.mTermuxTerminalViewClient.shareSessionTranscript();
                return true;
            case CONTEXT_MENU_SHARE_SELECTED_TEXT:
                if (!DataUtils.isNullOrEmpty(mContextMenuSelection))
                    ShareUtils.shareText(activity, activity.getString(R.string.title_share_selected_text),
                        mContextMenuSelection, activity.getString(R.string.title_share_selected_text_with));
                return true;
            case CONTEXT_MENU_STAGE_EVIDENCE:
                if (activateContextMenuSession(panes)) dock.stageSelection(mContextMenuSelection);
                return true;
            case CONTEXT_MENU_AUTOFILL_USERNAME:
                if (activateContextMenuSession(panes)) {
                    activity.mTerminalView.requestAutoFillUsername();
                    onAutofillRequested.accept(activity.mTerminalView);
                }
                return true;
            case CONTEXT_MENU_AUTOFILL_PASSWORD:
                if (activateContextMenuSession(panes)) {
                    activity.mTerminalView.requestAutoFillPassword();
                    onAutofillRequested.accept(activity.mTerminalView);
                }
                return true;
            case CONTEXT_MENU_RESET_TERMINAL_ID:
                resetSession(session, mContextMenuTerminal);
                return true;
            case CONTEXT_MENU_KILL_PROCESS_ID:
                if (session != null && session.isRunning()) activity.mTermuxTerminalSessionActivityClient.confirmKillProcess(session);
                return true;
            case CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON:
                toggleKeepScreenOn.run();
                return true;
            case CONTEXT_MENU_HELP_ID:
                ActivityUtils.startActivity(activity, new Intent(activity, HelpActivity.class));
                return true;
            case CONTEXT_MENU_SETTINGS_ID:
                ActivityUtils.startActivity(activity, new Intent(activity, SettingsActivity.class));
                return true;
            case CONTEXT_MENU_REPORT_ID:
                if (activateContextMenuSession(panes)) activity.mTermuxTerminalViewClient.reportIssueFromTranscript();
                return true;
            default:
                return false;
        }
    }

    void close(Menu menu) {
        TerminalView terminal = mContextMenuTerminal;
        mContextMenuTerminal = null;
        mContextMenuSession = null;
        mContextMenuSelection = null;
        if (terminal != null) terminal.onContextMenuClosed(menu);
    }

    private boolean activateContextMenuSession(TerminalPaneLayout panes) {
        TerminalSession session = mContextMenuSession;
        if (session == null) return false;
        if (mContextMenuTerminal.getCurrentSession() == session) panes.activate(mContextMenuTerminal);
        else if (activity.mTermuxService != null && activity.mTermuxService.getIndexOfSession(session) >= 0)
            activity.mTermuxTerminalSessionActivityClient.setCurrentSession(session);
        return activity.getCurrentSession() == session;
    }

    private void resetSession(TerminalSession session, TerminalView terminal) {
        if (session != null) {
            session.reset();
            activity.showToast(activity.getResources().getString(R.string.msg_terminal_reset), true);

            // A reset re-enables the cursor after tput civis. Restart only the view showing
            // the reset session, even if the active pane changed while the menu was open.
            if (terminal.getCurrentSession() == session) terminal.setTerminalCursorBlinkerState(true, true);
        }
    }
}
