package com.termux.app.terminal;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.theme.NightMode;
import com.termux.shared.theme.ThemeUtils;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.List;

public class TermuxSessionsListViewController extends ArrayAdapter<TermuxSession> implements AdapterView.OnItemClickListener, AdapterView.OnItemLongClickListener {

    final TermuxActivity mActivity;
    private final boolean darkTheme;
    private AlertDialog activeDialog;

    private final StyleSpan boldSpan = new StyleSpan(Typeface.BOLD);
    private final StyleSpan italicSpan = new StyleSpan(Typeface.ITALIC);

    private static final class ViewHolder {
        final TextView titleView;
        int position = Integer.MIN_VALUE;
        String name, title;
        boolean running;
        int color;

        ViewHolder(TextView titleView) {
            this.titleView = titleView;
            running = (titleView.getPaintFlags() & Paint.STRIKE_THRU_TEXT_FLAG) == 0;
            color = titleView.getCurrentTextColor();
        }
    }

    public TermuxSessionsListViewController(TermuxActivity activity, List<TermuxSession> sessionList) {
        super(activity.getApplicationContext(), R.layout.item_terminal_sessions_list, sessionList);
        this.mActivity = activity;
        darkTheme = ThemeUtils.shouldEnableDarkTheme(activity, NightMode.getAppNightMode().getName());
    }

    private TerminalSession safeGetItem(int position) {
        TermuxSession item = position >= 0 && position < getCount() ? getItem(position) : null;
        return item == null ? null : item.getTerminalSession();
    }

    @SuppressLint("SetTextI18n")
    @NonNull
    @Override
    public View getView(int position, View convertView, @NonNull ViewGroup parent) {
        ViewHolder row;
        if (convertView == null) {
            LayoutInflater inflater = mActivity.getLayoutInflater();
            convertView = inflater.inflate(R.layout.item_terminal_sessions_list, parent, false);
            TextView titleView = convertView.findViewById(R.id.session_title);
            if (darkTheme)
                titleView.setBackground(ContextCompat.getDrawable(mActivity, R.drawable.session_background_black_selected));
            row = new ViewHolder(titleView);
            convertView.setTag(row);
        } else {
            row = (ViewHolder) convertView.getTag();
        }

        TerminalSession session = safeGetItem(position);
        int boundPosition = session == null ? -1 : position;
        String name = session == null ? null : session.mSessionName;
        String title = session == null ? null : session.getTitle();
        if (row.position != boundPosition || !TextUtils.equals(row.name, name) || !TextUtils.equals(row.title, title)) {
            row.position = boundPosition;
            row.name = name;
            row.title = title;
            row.titleView.setText(session == null ? "null session" : sessionLabel(position, name, title));
        }

        boolean running = session == null || session.isRunning();
        if (running != row.running) {
            row.running = running;
            int flags = row.titleView.getPaintFlags();
            row.titleView.setPaintFlags(running ? flags & ~Paint.STRIKE_THRU_TEXT_FLAG : flags | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        int color = running || session.getExitStatus() == 0 ? (darkTheme ? Color.WHITE : Color.BLACK) : Color.RED;
        if (color != row.color) {
            row.color = color;
            row.titleView.setTextColor(color);
        }
        return convertView;
    }

    private CharSequence sessionLabel(int position, String name, String title) {
        String numberPart = "[" + (position + 1) + "] ";
        String sessionNamePart = TextUtils.isEmpty(name) ? "" : name;
        String sessionTitlePart = TextUtils.isEmpty(title) ? "" : (sessionNamePart.isEmpty() ? "" : "\n") + title;
        SpannableString label = new SpannableString(numberPart + sessionNamePart + sessionTitlePart);
        int boldEnd = numberPart.length() + sessionNamePart.length();
        label.setSpan(boldSpan, 0, boldEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!sessionTitlePart.isEmpty()) label.setSpan(italicSpan, boldEnd, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return label;
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        TerminalSession clickedSession = safeGetItem(position);
        if (clickedSession == null) return;
        mActivity.getTermuxTerminalSessionClient().setCurrentSession(clickedSession);
        mActivity.getDrawer().closeDrawers();
    }

    @Override
    public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
        TerminalSession selectedSession = safeGetItem(position);
        if (selectedSession == null) return true;

        dismissDialog();
        List<CharSequence> actions = new ArrayList<>();
        actions.add(mActivity.getString(R.string.action_rename_session));
        actions.add(mActivity.getString(R.string.action_exit_session));
        if (selectedSession != mActivity.getCurrentSession()) actions.add(mActivity.getString(R.string.split_beside));
        activeDialog = new AlertDialog.Builder(mActivity).setItems(actions.toArray(new CharSequence[0]), (dialog, which) -> {
            TermuxService service = mActivity.getTermuxService();
            if (service == null || service.getIndexOfSession(selectedSession) < 0 ||
                mActivity.isFinishing() || mActivity.isDestroyed()) return;
            if (which == 0)
                mActivity.getTermuxTerminalSessionClient().renameSession(selectedSession);
            else if (which == 1)
                mActivity.getTermuxTerminalSessionClient().confirmSessionExit(selectedSession);
            else
                mActivity.openSessionBeside(selectedSession);
        }).create();
        activeDialog.setOnDismissListener(dismissed -> {
            if (activeDialog == dismissed) activeDialog = null;
        });
        activeDialog.show();
        return true;
    }

    private void dismissDialog() {
        if (activeDialog == null) return;
        activeDialog.dismiss();
        activeDialog = null;
    }

}
