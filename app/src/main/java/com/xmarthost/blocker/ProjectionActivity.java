package com.xmarthost.blocker;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

/** Invisible activity that asks Android 9/10 for screen-capture consent, then starts CaptureService. */
public class ProjectionActivity extends Activity {
    private static final int REQ = 42;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ);
        } catch (Throwable t) {
            DiagLog.log(this, "capture: no consent screen: " + t);
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ) {
            if (resultCode == RESULT_OK && data != null) {
                Intent s = new Intent(this, CaptureService.class)
                        .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(CaptureService.EXTRA_DATA, data);
                startForegroundService(s);
            } else {
                new Prefs(this).setLong(Prefs.CAPTURE_DECLINED_AT, System.currentTimeMillis());
                Toast.makeText(this, "XMart Blocker needs screen capture to find Shorts on this TV",
                        Toast.LENGTH_LONG).show();
            }
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
