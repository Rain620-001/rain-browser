// Copyright 2026 The Rain Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.rain;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;

import org.chromium.base.ContextUtils;
import org.chromium.build.annotations.NullMarked;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.ChromeTabbedActivity;
import org.chromium.chrome.browser.app.tabwindow.TabWindowManagerSingleton;
import org.chromium.chrome.browser.browsing_data.BrowsingDataBridge;
import org.chromium.chrome.browser.browsing_data.BrowsingDataType;
import org.chromium.chrome.browser.browsing_data.TimePeriod;
import org.chromium.chrome.browser.lifetime.ApplicationLifetime;
import org.chromium.chrome.browser.multiwindow.RainWorkspaces;
import org.chromium.chrome.browser.profiles.ProfileManager;
import org.chromium.chrome.browser.tabmodel.TabClosureParams;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelSelector;
import org.chromium.chrome.browser.tabmodel.TabModelUtils;
import org.chromium.chrome.browser.ui.appmenu.AppMenuItemProperties;
import org.chromium.components.browser_ui.settings.ChromeBaseCheckBoxPreference;
import org.chromium.components.browser_ui.settings.ChromeSwitchPreference;
import org.chromium.components.browser_ui.styles.SemanticColorUtils;
import org.chromium.ui.modelutil.MVCListAdapter.ListItem;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Rain Browser: Exit, and deleting browsing data on exit.
 *
 * <p>"Exit" in the app menu closes Rain (all workspaces). Back on the last page also exits when
 * "Ask before exiting" or "Auto-clear on exit" is on (otherwise it leaves Rain in the background,
 * as before).
 *
 * <p>Settings > Privacy and security > "Delete on exit" picks what to delete: open tabs, history,
 * cookies and site data, cache. "Ask before exiting" shows a dialog on exit where the data to
 * delete can be ticked. "Auto-clear on exit" deletes the picked data on every exit without asking
 * (with "Ask before exiting" also on, the dialog starts with the picked data ticked). When Rain was
 * closed some other way (swiped away from Recents, or closed by Android), the picked data is
 * deleted the next time Rain starts.
 */
@NullMarked
public final class RainExit {
    private static final String PREF_TABS = "rain_exit_delete_tabs";
    private static final String PREF_HISTORY = "rain_exit_delete_history";
    private static final String PREF_COOKIES = "rain_exit_delete_cookies";
    private static final String PREF_CACHE = "rain_exit_delete_cache";
    private static final String PREF_ASK = "rain_exit_ask";
    private static final String PREF_AUTO_CLEAR = "rain_exit_auto_clear";

    // True while Rain runs; false after Exit. Still true at start = Rain was closed another way.
    private static final String PREF_SESSION_OPEN = "rain_exit_session_open";
    // Tabs deleted on exit are closed again at start, in case closing them wasn't saved in time.
    private static final String PREF_CLOSE_TABS_AT_START = "rain_exit_close_tabs_at_start";

    private static final String[] KEYS = {PREF_TABS, PREF_HISTORY, PREF_COOKIES, PREF_CACHE};
    private static final String[] NAMES = {
        "Open tabs", "History", "Cookies and site data", "Cache"
    };
    private static final String[] SUMMARIES = {
        "Closes the tabs of every workspace",
        "Pages visited, searches and recently closed tabs",
        "Signs you out of most sites, in every workspace",
        "Images and files saved to load sites faster"
    };

    // Windows restored at start get their tabs closed until then (when tabs are to be deleted).
    private static final long CLOSE_TABS_AT_START_MS = 20_000;
    private static final long CLEAR_TIMEOUT_MS = 10_000;

    private static boolean sStartChecked;
    private static long sCloseTabsUntil;
    private static final Set<Integer> sWindowsTabsClosed = new HashSet<>();
    private static boolean sExiting;

    private RainExit() {}

    private static SharedPreferences prefs() {
        return ContextUtils.getAppSharedPreferences();
    }

    private static boolean[] getPicked() {
        boolean[] picked = new boolean[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) picked[i] = prefs().getBoolean(KEYS[i], false);
        return picked;
    }

    private static boolean any(boolean[] picked) {
        for (boolean b : picked) if (b) return true;
        return false;
    }

    // ------------------------------------------------------------------ the app menu

    /** Names the app menu's "Exit" item (built like the Settings item, with R.id.rain_exit_menu_id). */
    public static ListItem labelMenuItem(ListItem item, Context context) {
        item.model.set(AppMenuItemProperties.TITLE, "Exit");
        // The icon is white: give it the color of the other menu icons.
        Drawable icon = item.model.get(AppMenuItemProperties.ICON);
        if (icon != null) {
            icon = icon.mutate();
            icon.setTint(SemanticColorUtils.getDefaultIconColor(context));
            item.model.set(AppMenuItemProperties.ICON, icon);
        }
        return item;
    }

    /** "Exit" in the app menu. */
    public static void exit(Activity activity) {
        if (sExiting) return;
        boolean auto = prefs().getBoolean(PREF_AUTO_CLEAR, false);
        boolean[] picked = auto ? getPicked() : new boolean[KEYS.length];
        if (prefs().getBoolean(PREF_ASK, false)) {
            showExitDialog(activity, picked);
        } else {
            exitAndDelete(picked);
        }
    }

    /**
     * Back on the last page, where Rain would go to the background. Returns true if Rain exits (or
     * asks to) instead.
     */
    public static boolean onBackLeavesRain(Activity activity) {
        if (!prefs().getBoolean(PREF_ASK, false) && !prefs().getBoolean(PREF_AUTO_CLEAR, false)) {
            return false;
        }
        exit(activity);
        return true;
    }

    private static void showExitDialog(Activity activity, boolean[] picked) {
        boolean[] checked = picked.clone();
        new AlertDialog.Builder(activity)
                .setTitle("Exit Rain? Also delete:")
                .setMultiChoiceItems(
                        NAMES, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Exit", (dialog, which) -> exitAndDelete(checked))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------------ deleting and exiting

    private static void exitAndDelete(boolean[] delete) {
        if (sExiting) return;
        sExiting = true;
        if (!any(delete)) {
            finishExit(false);
            return;
        }
        Toast.makeText(ContextUtils.getApplicationContext(), "Deleting…", Toast.LENGTH_SHORT)
                .show();
        boolean tabs = delete[0];
        deleteData(delete, () -> finishExit(tabs));
    }

    private static void finishExit(boolean tabsDeleted) {
        prefs().edit()
                .putBoolean(PREF_SESSION_OPEN, false)
                .putBoolean(PREF_CLOSE_TABS_AT_START, tabsDeleted)
                .commit();
        // Closes every window and the browser, like Chromium's own relaunch (without the restart).
        ApplicationLifetime.terminate(false);
    }

    /** Deletes the data ticked in {@code delete} (in the order of KEYS), then runs {@code done}. */
    private static void deleteData(boolean[] delete, Runnable done) {
        List<Integer> types = new ArrayList<>();
        if (delete[0]) types.add(BrowsingDataType.TABS);
        if (delete[1]) types.add(BrowsingDataType.HISTORY);
        if (delete[2]) types.add(BrowsingDataType.SITE_DATA);
        if (delete[3]) types.add(BrowsingDataType.CACHE);
        // The other workspaces keep their cookies and cache in their own storage.
        if (delete[2] || delete[3]) RainWorkspaces.clearWorkspaceStorage(delete[2], delete[3]);

        int[] dataTypes = new int[types.size()];
        for (int i = 0; i < dataTypes.length; i++) dataTypes[i] = types.get(i);

        Handler handler = new Handler(Looper.getMainLooper());
        boolean[] ran = new boolean[1];
        Runnable once =
                () -> {
                    if (ran[0]) return;
                    ran[0] = true;
                    done.run();
                };
        handler.postDelayed(once, CLEAR_TIMEOUT_MS);
        BrowsingDataBridge.getForProfile(ProfileManager.getLastUsedRegularProfile())
                .clearBrowsingData(once::run, dataTypes, TimePeriod.ALL_TIME);
    }

    // ------------------------------------------------------------------ the next start

    /**
     * Called when a browser window comes on screen (native is running). The first time, deletes
     * the picked data if Rain was closed without Exit while "Auto-clear on exit" is on.
     */
    public static void onWindowResumed(Activity activity) {
        if (!sStartChecked) {
            sStartChecked = true;
            boolean closedWithoutExit = prefs().getBoolean(PREF_SESSION_OPEN, false);
            boolean closeTabs = prefs().getBoolean(PREF_CLOSE_TABS_AT_START, false);
            prefs().edit()
                    .putBoolean(PREF_SESSION_OPEN, true)
                    .putBoolean(PREF_CLOSE_TABS_AT_START, false)
                    .apply();
            if (closedWithoutExit && prefs().getBoolean(PREF_AUTO_CLEAR, false)) {
                boolean[] picked = getPicked();
                closeTabs |= picked[0];
                picked[0] = false;
                if (any(picked)) deleteData(picked, () -> {});
            }
            if (closeTabs) sCloseTabsUntil = System.currentTimeMillis() + CLOSE_TABS_AT_START_MS;
        }
        maybeCloseRestoredTabs(activity);
    }

    private static void maybeCloseRestoredTabs(Activity activity) {
        if (System.currentTimeMillis() > sCloseTabsUntil
                || !(activity instanceof ChromeTabbedActivity)) {
            return;
        }
        int windowId = TabWindowManagerSingleton.getInstance().getIdForWindow(activity);
        if (!sWindowsTabsClosed.add(windowId)) return;
        TabModelSelector selector = ((ChromeTabbedActivity) activity).getTabModelSelector();
        if (selector == null) return;
        TabModelUtils.runOnTabStateInitialized(
                selector,
                s -> {
                    TabModel model = s.getModel(/* incognito= */ false);
                    if (model.getCount() == 0) return;
                    model.getTabRemover()
                            .closeTabs(
                                    TabClosureParams.closeAllTabs()
                                            .allowUndo(false)
                                            .hideTabGroups(false)
                                            .build(),
                                    /* allowDialog= */ false);
                });
    }

    // ------------------------------------------------------------------ Settings

    /** Adds "Delete on exit" to Settings > Privacy and security. */
    public static void addPreferences(PreferenceFragmentCompat fragment) {
        Context context = fragment.getPreferenceManager().getContext();
        PreferenceCategory category = new PreferenceCategory(context);
        category.setTitle("Delete on exit");
        category.setIconSpaceReserved(false);
        fragment.getPreferenceScreen().addPreference(category);

        for (int i = 0; i < KEYS.length; i++) {
            ChromeBaseCheckBoxPreference box = new ChromeBaseCheckBoxPreference(context, null);
            box.setKey(KEYS[i]);
            box.setPersistent(false);
            box.setIconSpaceReserved(false);
            box.setTitle(NAMES[i]);
            box.setSummary(SUMMARIES[i]);
            box.setChecked(prefs().getBoolean(KEYS[i], false));
            String key = KEYS[i];
            box.setOnPreferenceChangeListener(
                    (preference, newValue) -> {
                        prefs().edit().putBoolean(key, (boolean) newValue).apply();
                        return true;
                    });
            category.addPreference(box);
        }

        category.addPreference(
                buildSwitch(
                        context,
                        PREF_ASK,
                        "Ask before exiting",
                        "Exit in the menu, and Back on the last page, ask first. You can tick what"
                                + " to delete."));
        category.addPreference(
                buildSwitch(
                        context,
                        PREF_AUTO_CLEAR,
                        "Auto-clear on exit",
                        "Deletes the data ticked above whenever Rain closes. If Rain is swiped"
                                + " away or closed by Android, it's deleted the next time Rain"
                                + " starts."));
    }

    private static Preference buildSwitch(Context context, String key, String title, String summary) {
        ChromeSwitchPreference pref = new ChromeSwitchPreference(context);
        pref.setKey(key);
        pref.setPersistent(false);
        pref.setIconSpaceReserved(false);
        pref.setTitle(title);
        pref.setSummary(summary);
        pref.setChecked(prefs().getBoolean(key, false));
        pref.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    prefs().edit().putBoolean(key, (boolean) newValue).apply();
                    return true;
                });
        return pref;
    }
}
