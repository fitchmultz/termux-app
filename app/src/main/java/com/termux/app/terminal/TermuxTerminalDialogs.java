package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.os.Environment;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.models.UserAction;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Builds terminal URL and transcript-report dialogs and assembles confirmed reports. */
final class TermuxTerminalDialogs {
    private TermuxTerminalDialogs() {}

    static AlertDialog selectUrl(Context context, CharSequence[] urls) {
        if (urls.length == 0) {
            return new AlertDialog.Builder(context).setMessage(R.string.title_select_url_none_found).create();
        }
        // Click to copy url to clipboard:
        final AlertDialog dialog = new AlertDialog.Builder(context).setItems(urls, (di, which) -> {
            String url = (String) urls[which];
            ShareUtils.copyTextToClipboard(context, url, context.getString(R.string.msg_select_url_copied_to_clipboard));
        }).setTitle(R.string.title_select_url_dialog).create();

        // Long press to open URL:
        dialog.setOnShowListener(di -> {
            ListView lv = dialog.getListView();
            lv.setOnItemLongClickListener((parent, view, position, id) -> {
                dialog.dismiss();
                String url = (String) urls[position];
                ShareUtils.openUrl(context, url);
                return true;
            });
        });
        return dialog;
    }

    static AlertDialog confirmReport(Context context, Consumer<Boolean> onConfirm) {
        AlertDialog.Builder builder = new AlertDialog.Builder(context, com.termux.shared.R.style.Theme_MessageDialog_DayNight);
        View view = LayoutInflater.from(builder.getContext()).inflate(com.termux.shared.R.layout.dialog_show_message, null);
        if (view != null) {
            builder.setView(view);
            TextView titleView = view.findViewById(com.termux.shared.R.id.dialog_title);
            if (titleView != null) titleView.setText(context.getString(R.string.title_report_issue_with_app_name,
                TermuxConstants.TERMUX_APP_NAME));
            TextView messageView = view.findViewById(com.termux.shared.R.id.dialog_message);
            if (messageView != null) messageView.setText(R.string.msg_add_termux_debug_info);
        }
        builder.setPositiveButton(com.termux.shared.R.string.action_yes, (dialog, which) -> onConfirm.accept(true));
        builder.setNegativeButton(com.termux.shared.R.string.action_no, (dialog, which) -> onConfirm.accept(false));

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> applyDialogButtonTextColors(dialog));
        return dialog;
    }

    private static void applyDialogButtonTextColors(AlertDialog dialog) {
        TypedArray ta = dialog.getContext().obtainStyledAttributes(new int[]{android.R.attr.textColorPrimary});
        ColorStateList textColors = ta.getColorStateList(0);
        int fallbackColor = ta.getColor(0, 0xFF000000);
        ta.recycle();

        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button button = dialog.getButton(which);
            if (button == null) continue;
            if (textColors != null) button.setTextColor(textColors);
            else button.setTextColor(fallbackColor);
        }
    }

    static ReportInfo buildTranscriptReportInfo(Context appContext, String transcriptText, boolean addTermuxDebugInfo,
                                                BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) return null;

        StringBuilder reportString = new StringBuilder();
        reportString.append("## Transcript\n");
        reportString.append("\n").append(MarkdownUtils.getMarkdownCodeForString(transcriptText, true));
        reportString.append("\n##\n");

        if (addTermuxDebugInfo) {
            reportString.append("\n\n").append(TermuxUtils.getAppInfoMarkdownString(appContext, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES));
        } else {
            reportString.append("\n\n").append(TermuxUtils.getAppInfoMarkdownString(appContext, TermuxUtils.AppInfoMode.TERMUX_PACKAGE));
        }

        if (cancelled.getAsBoolean()) return null;

        reportString.append("\n\n").append(AndroidUtils.getDeviceInfoMarkdownString(appContext, true));

        String termuxAptInfo = TermuxUtils.geAPTInfoMarkdownString(appContext);
        if (termuxAptInfo != null)
            reportString.append("\n\n").append(termuxAptInfo);

        if (addTermuxDebugInfo) {
            if (cancelled.getAsBoolean()) return null;
            String termuxDebugInfo = TermuxUtils.getTermuxDebugMarkdownString(appContext);
            if (termuxDebugInfo != null)
                reportString.append("\n\n").append(termuxDebugInfo);
        }

        if (cancelled.getAsBoolean()) return null;

        String title = appContext.getString(R.string.title_report_issue_with_app_name, TermuxConstants.TERMUX_APP_NAME);
        String userActionName = UserAction.REPORT_ISSUE_FROM_TRANSCRIPT.getName();
        String savePath = Environment.getExternalStorageDirectory() + "/" +
            FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + userActionName + ".log", true, true);
        ReportInfo reportInfo = new ReportInfo(userActionName,
            TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY_NAME, title);
        reportInfo.setReportString(reportString.toString());
        reportInfo.setReportSaveFileLabelAndPath(userActionName, savePath);
        return reportInfo;
    }
}
