package com.libremobileos.freeform.server.ui;

import static com.libremobileos.freeform.server.Debug.dlog;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.util.ArrayMap;
import android.util.Slog;

import java.util.ArrayList;
import java.util.HashMap;

public class FreeformWindowManager {
    private static final HashMap<String, FreeformWindow> freeformWindows = new HashMap<>(1);
    // Accessed on the freeform UI handler, from bottom to top.
    private static final ArrayList<FreeformWindow> windowOrder = new ArrayList<>();
    private static final String TAG = "FreeformWindowManager";

    public static void addWindow(
            Handler handler, Context context,
            String packageName, String activityName, int userId, int taskId,
            PendingIntent pendingIntent, int width, int height, int densityDpi) {
        AppConfig appConfig = new AppConfig(packageName, activityName, pendingIntent, userId, taskId);
        FreeformConfig freeformConfig = new FreeformConfig(width, height, densityDpi);
        FreeformWindow window = new FreeformWindow(handler, context, appConfig, freeformConfig);
        dlog(TAG, "addWindow: " + packageName + "/" + activityName + ", freeformId=" + window.getFreeformId()
                + ", existing freeformWindows=" + freeformWindows);
        FreeformWindow oldWindow = freeformWindows.get(window.getFreeformId());
        if (oldWindow != null) {
            oldWindow.destroy("addWindow", true);
        }
        freeformWindows.put(window.getFreeformId(), window);
        windowOrder.add(window);
        window.initialize();
    }

    public static void closeWindow(String freeformId) {
        FreeformWindow window = freeformWindows.get(freeformId);
        if (window != null) {
            window.close();
        }
    }

    public static void removeWindow(FreeformWindow window) {
        freeformWindows.remove(window.getFreeformId(), window);
        windowOrder.remove(window);
    }

    public static void raiseWindow(FreeformWindow window) {
        final int index = windowOrder.indexOf(window);
        if (index >= 0 && index < windowOrder.size() - 1 && window.raise()) {
            windowOrder.remove(index);
            windowOrder.add(window);
        }
    }
}
