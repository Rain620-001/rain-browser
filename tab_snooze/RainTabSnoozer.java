// Copyright 2026 The Rain Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.rain;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;

import org.chromium.base.ApplicationStatus;
import org.chromium.base.ContextUtils;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.browser.ChromeTabbedActivity;
import org.chromium.chrome.browser.tab.Tab;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelSelector;
import org.chromium.components.tabs.TabAlert;
import org.chromium.content_public.browser.WebContents;

/**
 * Rain Browser: snoozing tabs to save memory.
 *
 * <p>A snoozed tab lets go of its page (the page's memory and process are freed) but stays in the
 * tab list with its title, history and scroll position. It loads again when it is opened. Tabs are
 * snoozed from their long-press menu in the tab switcher ("Snooze tab"), and, if picked in
 * Settings > Tabs > "Snooze inactive tabs", by themselves once they haven't been looked at for a
 * while. The tab on screen and tabs playing sound or video are never snoozed by themselves.
 *
 * <p>Tabs restored when Rain starts are already snoozed: only the tab on screen loads.
 */
@NullMarked
public final class RainTabSnoozer {
    private static final String PREF_SNOOZE_MINUTES = "rain_snooze_inactive_minutes";
    private static final int NEVER = 0;
    private static final int[] CHOICES = {NEVER, 5, 15, 30, 60, 180, 720};
    private static final String[] CHOICE_NAMES = {
        "Never",
        "After 5 minutes",
        "After 15 minutes",
        "After 30 minutes",
        "After 1 hour",
        "After 3 hours",
        "After 12 hours"
    };
    private static final long CHECK_INTERVAL_MS = 60_000;

    private static @Nullable Handler sHandler;
    private static boolean sChecking;

    private RainTabSnoozer() {}

    /** Whether the long-press menu of {@code tab} offers "Snooze tab". */
    public static boolean canSnooze(@Nullable Tab tab) {
        return tab != null
                && !tab.isClosing()
                && !tab.isFrozen()
                && tab.isHidden()
                && tab.getWebContents() != null;
    }

    /** Snoozes {@code tab} now ("Snooze tab" in its long-press menu). */
    public static void snooze(Tab tab) {
        Context context = ContextUtils.getApplicationContext();
        if (!canSnooze(tab)) {
            Toast.makeText(
                            context,
                            "This tab is on screen. Switch to another tab to snooze it.",
                            Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        tab.discard();
        Toast.makeText(context, "Tab snoozed. It loads again when you open it.", Toast.LENGTH_SHORT)
                .show();
    }

    /** Starts checking for inactive tabs (called when a browser window comes on screen). */
    public static void start() {
        if (sChecking) return;
        sChecking = true;
        handler().postDelayed(RainTabSnoozer::checkAndReschedule, CHECK_INTERVAL_MS);
    }

    private static Handler handler() {
        if (sHandler == null) sHandler = new Handler(Looper.getMainLooper());
        return sHandler;
    }

    private static void checkAndReschedule() {
        try {
            snoozeInactiveTabs();
        } finally {
            handler().postDelayed(RainTabSnoozer::checkAndReschedule, CHECK_INTERVAL_MS);
        }
    }

    private static int getSnoozeMinutes() {
        int minutes = ContextUtils.getAppSharedPreferences().getInt(PREF_SNOOZE_MINUTES, NEVER);
        for (int choice : CHOICES) {
            if (choice == minutes) return minutes;
        }
        return NEVER;
    }

    private static void snoozeInactiveTabs() {
        int minutes = getSnoozeMinutes();
        if (minutes == NEVER) return;
        long cutoff = System.currentTimeMillis() - minutes * 60_000L;
        for (Activity activity : ApplicationStatus.getRunningActivities()) {
            if (!(activity instanceof ChromeTabbedActivity)) continue;
            TabModelSelector selector = ((ChromeTabbedActivity) activity).getTabModelSelector();
            if (selector == null || !selector.isTabStateInitialized()) continue;
            for (TabModel model : selector.getModels()) {
                for (int i = 0; i < model.getCount(); i++) {
                    Tab tab = model.getTabAt(i);
                    if (tab != null && shouldSnoozeByItself(tab, cutoff)) tab.discard();
                }
            }
        }
    }

    private static boolean shouldSnoozeByItself(Tab tab, long cutoff) {
        if (!canSnooze(tab)) return false;
        long lastShown = tab.getTimestampMillis();
        if (lastShown <= 0 || lastShown > cutoff) return false;
        WebContents webContents = tab.getWebContents();
        if (webContents == null || webContents.isDestroyed()) return false;
        // A page playing sound or video keeps playing.
        if (webContents.hasActiveEffectivelyFullscreenVideo()) return false;
        if (tab.isShowingErrorPage()) return false;
        return !isAudible(tab);
    }

    private static boolean isAudible(Tab tab) {
        // Playing sound (even muted), picture-in-picture, recording or sharing the screen.
        return tab.getAlertState() != TabAlert.NONE;
    }

    /** Adds "Snooze inactive tabs" to Settings > Tabs. */
    public static void addPreference(PreferenceFragmentCompat fragment) {
        Context context = fragment.getPreferenceManager().getContext();
        PreferenceCategory category = new PreferenceCategory(context);
        category.setTitle("Memory");
        category.setIconSpaceReserved(false);
        fragment.getPreferenceScreen().addPreference(category);

        String[] values = new String[CHOICES.length];
        for (int i = 0; i < values.length; i++) values[i] = String.valueOf(CHOICES[i]);

        ListPreference pref = new ListPreference(context);
        pref.setKey(PREF_SNOOZE_MINUTES);
        pref.setPersistent(false);
        pref.setIconSpaceReserved(false);
        pref.setTitle("Snooze inactive tabs");
        pref.setDialogTitle("Snooze tabs you haven't opened");
        pref.setEntries(CHOICE_NAMES);
        pref.setEntryValues(values);
        pref.setValue(String.valueOf(getSnoozeMinutes()));
        pref.setSummaryProvider(
                (Preference.SummaryProvider<ListPreference>)
                        p -> {
                            if (String.valueOf(NEVER).equals(p.getValue())) {
                                return "Never. Tabs stay loaded until you snooze them from their"
                                        + " long-press menu in the tab switcher.";
                            }
                            return p.getEntry()
                                    + " without being opened, a tab lets go of its page to save"
                                    + " memory. It loads again when you open it. Tabs playing"
                                    + " sound or video stay loaded.";
                        });
        pref.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    ContextUtils.getAppSharedPreferences()
                            .edit()
                            .putInt(PREF_SNOOZE_MINUTES, Integer.parseInt(String.valueOf(newValue)))
                            .apply();
                    return true;
                });
        category.addPreference(pref);
    }
}
