package com.mobileftp.ui.client

import android.content.pm.ActivityInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Smoke test for the same ZXing intent used by ClientScreen. */
@RunWith(AndroidJUnit4::class)
class PortraitScannerTest {
    @Test
    fun scannerOpensInPortrait() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setCaptureActivity(PortraitCaptureActivity::class.java)
            setOrientationLocked(true)
            setBeepEnabled(false)
        }

        val intent = ScanContract().createIntent(context, options)
        val scenario = ActivityScenario.launch<PortraitCaptureActivity>(intent)
        try {
            scenario.onActivity { activity ->
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
            }
        } finally {
            scenario.close()
        }
    }
}
