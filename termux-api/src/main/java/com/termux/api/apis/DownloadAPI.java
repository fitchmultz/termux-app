package com.termux.api.apis;

import android.app.DownloadManager;
import android.app.DownloadManager.Request;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.File;

public class DownloadAPI {

    private static final String LOG_TAG = "DownloadAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, intent, out -> {
            Uri downloadUri = intent.getData();
            if (downloadUri == null) {
                out.println("No download URI specified");
                return;
            }
            downloadUri = downloadUri.normalizeScheme();
            String scheme = downloadUri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                out.println("Download URI must use HTTP or HTTPS");
                return;
            }

            String title = intent.getStringExtra("title");
            String description = intent.getStringExtra("description");
            String path = intent.getStringExtra("path");
            if (path != null && path.isEmpty()) {
                out.println("Download path must not be empty");
                return;
            }

            DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) {
                out.println("Download manager is unavailable");
                return;
            }

            try {
                Request req = new Request(downloadUri);
                req.setNotificationVisibility(Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setVisibleInDownloadsUi(true);

                if (title != null)
                    req.setTitle(title);

                if (description != null)
                    req.setDescription(description);

                if (path != null)
                    req.setDestinationUri(Uri.fromFile(new File(path)));

                if (manager.enqueue(req) == -1) out.println("Download manager could not queue the download");
            } catch (IllegalArgumentException | SecurityException | IllegalStateException e) {
                out.println("Cannot queue download: " + e.getMessage());
            }
        });
    }
}
