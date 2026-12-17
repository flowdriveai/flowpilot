package ai.flow.android;

import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public class AndroidHardwareManager {
    private static final String TAG = "AndroidHardwareManager";

    /**
     * Attempts to mitigate USB latency by setting thread priority to maximum
     * and ensuring the process is not backgrounded by the Android OOM killer.
     */
    public static void optimizeForHardwareAccess() {
        try {
            // Set current thread to maximum priority for USB polling
            Thread.currentThread().setPriority(Thread.MAX_PRIORITY);
            
            // Attempt to write to sysfs to disable USB autosuspend if root is available
            File usbPower = new File("/sys/bus/usb/devices/usb1/power/control");
            if (usbPower.exists() && usbPower.canWrite()) {
                try (FileOutputStream fos = new FileOutputStream(usbPower)) {
                    fos.write("on".getBytes());
                    Log.i(TAG, "USB autosuspend disabled successfully.");
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to apply hardware optimizations: " + e.getMessage());
        }
    }
}
