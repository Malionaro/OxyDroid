package com.oxydroid;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;

/**
 * Meta Quest: the launcher is a window some way off, pointed at with a controller. Everything in it is
 * drawn larger than on a phone in the hand, so the text reads and the buttons are easy to hit.
 */
final class QuestUi {
    private static final float SCALE = 1.2f;

    private QuestUi() {}

    private static boolean isQuest() {
        return "Oculus".equalsIgnoreCase(Build.MANUFACTURER) || "Meta".equalsIgnoreCase(Build.MANUFACTURER);
    }

    /** From attachBaseContext, after super. The window measures fewer dp then, and layouts choose by that. */
    static void enlarge(Activity activity, Context base) {
        if (!isQuest()) return;
        Configuration now = base.getResources().getConfiguration();
        Configuration larger = new Configuration();   // only what is set here changes
        larger.densityDpi = Math.round(now.densityDpi * SCALE);
        larger.screenWidthDp = Math.round(now.screenWidthDp / SCALE);
        larger.screenHeightDp = Math.round(now.screenHeightDp / SCALE);
        larger.smallestScreenWidthDp = Math.round(now.smallestScreenWidthDp / SCALE);
        activity.applyOverrideConfiguration(larger);
    }
}
