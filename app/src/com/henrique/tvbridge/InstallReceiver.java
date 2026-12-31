package com.henrique.tvbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

public class InstallReceiver extends BroadcastReceiver {
    /** Where the updater left the APK, so a failure can point to it. */
    static final String EXTRA_APK_PATH = "apk_path";

    @Override public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirm);
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "TV Bridge updated.", Toast.LENGTH_LONG).show();
            SelfEnable.tryEnable(context);
            AdbFix.kick(context);
        } else {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            String path = intent.getStringExtra(EXTRA_APK_PATH);
            Toast.makeText(context, "Update failed: " + msg + (path == null ? ""
                    : ". The APK is saved in " + path + ": open it with a file manager."),
                    Toast.LENGTH_LONG).show();
        }
    }
}
