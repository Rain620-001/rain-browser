// Copyright 2026 The Rain Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.multiwindow;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.preference.ListPreference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;

import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.base.ActivityState;
import org.chromium.base.ApplicationStatus;
import org.chromium.base.ContextUtils;
import org.chromium.base.IntentUtils;
import org.chromium.build.annotations.NullMarked;
import org.chromium.build.annotations.Nullable;
import org.chromium.chrome.R;
import org.chromium.chrome.browser.ChromeTabbedActivity;
import org.chromium.chrome.browser.app.tabwindow.TabWindowManagerSingleton;
import org.chromium.chrome.browser.content.WebContentsFactory;
import org.chromium.chrome.browser.multiwindow.MultiInstanceManager.CloseWindowAppSource;
import org.chromium.chrome.browser.multiwindow.MultiInstanceManager.PersistedInstanceType;
import org.chromium.chrome.browser.profiles.Profile;
import org.chromium.chrome.browser.tab.Tab;
import org.chromium.chrome.browser.tabmodel.SupportedProfileType;
import org.chromium.chrome.browser.tabwindow.TabWindowManager;
import org.chromium.chrome.browser.ui.appmenu.AppMenuItemProperties;
import org.chromium.content_public.browser.BrowserStartupController;
import org.chromium.content_public.browser.WebContents;
import org.chromium.ui.base.WindowAndroid;
import org.chromium.ui.modelutil.MVCListAdapter.ListItem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Rain Browser workspaces.
 *
 * <p>Each regular browser window is a workspace with its own name and tabs. All windows use the
 * same profile, so installed extensions are shared by every workspace. The list of workspaces is
 * Chromium's window manager ("Workspaces" in the app menu).
 *
 * <p>Each workspace keeps its own cookies and site storage: its tabs use their own storage
 * partition (see web_contents_factory.cc). The visits made there are tagged with the workspace, so
 * each workspace also shows its own history (see history_tab_helper.cc and visit_database.cc).
 *
 * <p>Closing a workspace keeps it, with its tabs, storage and history, under Inactive in the
 * Workspaces dialog, where tapping it opens it again. A workspace is deleted only from there (see
 * keep_workspaces.py). Deleting it erases its cookies, site storage, cache and history (see
 * rain_workspaces_android.cc). The main workspace (Workspace 1, which uses the browser's default
 * storage) can't be deleted.
 *
 * <p>A workspace that is off screen, and isn't the one used last, closes by itself after a delay
 * the user picks in Settings > Tabs (10 seconds by default). It is closed like Close in the
 * Workspaces dialog, so it keeps its tabs, storage and history under Inactive.
 */
@NullMarked
public final class RainWorkspaces {
    private static final String DEFAULT_NAME_PREFIX = "Workspace ";

    // The storage key of a workspace names its storage partition. The oldest workspace keeps the
    // browser's default storage (key ""), so the logins from before workspaces existed stay there.
    // Every other workspace gets a random key, so it starts with empty storage.
    private static final String PREF_STORAGE_KEY_PREFIX = "rain_ws_storage_key_";
    private static final String PREF_DEFAULT_STORAGE_TAKEN = "rain_ws_default_storage_taken";

    // The storage keys of deleted workspaces whose data is still to be erased. The data is erased
    // once the browser is running, so a workspace deleted early on is erased on the next start.
    private static final String PREF_PENDING_ERASE = "rain_ws_pending_erase";

    // Visits made in a workspace's storage are tagged "rain-ws:<key>". The history filter
    // "rain-ws:" matches every visit that isn't tagged with another workspace, which is the history
    // of the workspace that uses the default storage.
    private static final String HISTORY_TAG_PREFIX = "rain-ws:";
    public static final String EXTRA_HISTORY_FILTER = "app.rain.browser.WORKSPACE_HISTORY_FILTER";

    // How long, in seconds, a workspace stays open off screen. NEVER keeps it open.
    private static final String PREF_IDLE_CLOSE_SECONDS = "rain_ws_idle_close_seconds";
    private static final int DEFAULT_IDLE_CLOSE_SECONDS = 10;
    private static final int NEVER = -1;
    private static final int[] IDLE_CLOSE_CHOICES = {10, 30, 60, 300, 900, 1800, 3600, NEVER};
    private static final String[] IDLE_CLOSE_NAMES = {
        "After 10 seconds",
        "After 30 seconds",
        "After 1 minute",
        "After 5 minutes",
        "After 15 minutes",
        "After 30 minutes",
        "After 1 hour",
        "Never"
    };

    // The workspace used last stays open even off screen, so Rain comes back to it.
    private static int sLastUsedWindowId = TabWindowManager.INVALID_WINDOW_ID;
    // The storage key of the workspace on screen, sent to native once the browser has started.
    private static @Nullable String sActiveStorageKey;
    private static boolean sWaitingForStartup;
    private static final Map<Activity, Runnable> sCloseTimers = new HashMap<>();
    private static @Nullable Handler sHandler;

    private RainWorkspaces() {}

    /**
     * Gives a regular window the first free "Workspace N" name if it has no name yet. Incognito
     * windows are left unnamed.
     */
    static void maybeAssignDefaultName(int instanceId, @SupportedProfileType int profileType) {
        if (profileType == SupportedProfileType.OFF_THE_RECORD) return;
        if (!TextUtils.isEmpty(ChromeMultiInstancePersistentStore.readCustomTitle(instanceId))) {
            return;
        }
        Set<String> usedNames = new HashSet<>();
        for (int id : MultiWindowUtils.getPersistedInstanceIds(PersistedInstanceType.ANY)) {
            String title = ChromeMultiInstancePersistentStore.readCustomTitle(id);
            if (title != null) usedNames.add(title);
        }
        int n = 1;
        while (usedNames.contains(DEFAULT_NAME_PREFIX + n)) n++;
        ChromeMultiInstancePersistentStore.writeCustomTitle(instanceId, DEFAULT_NAME_PREFIX + n);
    }

    /** Returns the name of the workspace shown in {@code activity}, or null if it has none. */
    public static @Nullable String getName(@Nullable Activity activity) {
        if (activity == null) return null;
        int id = TabWindowManagerSingleton.getInstance().getIdForWindow(activity);
        if (id == TabWindowManager.INVALID_WINDOW_ID) return null;
        String title = ChromeMultiInstancePersistentStore.readCustomTitle(id);
        return TextUtils.isEmpty(title) ? null : title;
    }

    /** Adds the current workspace's name to the "Workspaces" app menu item. */
    public static ListItem labelMenuItem(ListItem item, Context context) {
        String name = getName(ContextUtils.activityFromContext(context));
        if (name != null) {
            item.model.set(
                    AppMenuItemProperties.TITLE,
                    context.getString(R.string.menu_manage_all_windows) + " · " + name);
        }
        return item;
    }

    /** Returns the storage key of the workspace a tab belongs to. "" means the default storage. */
    public static String getStorageKey(Tab tab) {
        if (tab.isOffTheRecord()) return "";
        WindowAndroid window = tab.getWindowAndroid();
        return window == null ? "" : getStorageKey(window.getActivity().get());
    }

    /** Returns the storage key of the workspace shown in a window. "" means the default storage. */
    public static String getStorageKey(@Nullable Activity activity) {
        if (activity == null) return "";
        int id = TabWindowManagerSingleton.getInstance().getIdForWindow(activity);
        if (id == TabWindowManager.INVALID_WINDOW_ID) return "";
        return getStorageKeyForInstance(id);
    }

    /** Whether the workspace shown in {@code window} uses the browser's default storage. */
    public static boolean usesDefaultStorage(@Nullable WindowAndroid window) {
        return window == null || getStorageKey(window.getActivity().get()).isEmpty();
    }

    private static String getStorageKeyForInstance(int instanceId) {
        // Incognito windows have no storage of their own to keep.
        if (isIncognitoWindow(instanceId)) return "";
        SharedPreferences prefs = ContextUtils.getAppSharedPreferences();
        String saved = prefs.getString(PREF_STORAGE_KEY_PREFIX + instanceId, null);
        if (saved != null) return saved;

        boolean takeDefault =
                !prefs.getBoolean(PREF_DEFAULT_STORAGE_TAKEN, false)
                        && isOldestWorkspace(instanceId);
        String key = takeDefault ? "" : UUID.randomUUID().toString();
        SharedPreferences.Editor editor =
                prefs.edit().putString(PREF_STORAGE_KEY_PREFIX + instanceId, key);
        if (takeDefault) editor.putBoolean(PREF_DEFAULT_STORAGE_TAKEN, true);
        editor.apply();
        return key;
    }

    private static boolean isIncognitoWindow(int instanceId) {
        if (!MultiWindowUtils.isMultiInstanceApi31Enabled()) return false;
        try {
            return ChromeMultiInstancePersistentStore.readProfileType(instanceId)
                    == SupportedProfileType.OFF_THE_RECORD;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether no regular workspace has a lower id than {@code instanceId}. */
    private static boolean isOldestWorkspace(int instanceId) {
        if (!MultiWindowUtils.isMultiInstanceApi31Enabled()) return instanceId == 0;
        try {
            for (int id : MultiWindowUtils.getPersistedInstanceIds(PersistedInstanceType.ANY)) {
                if (id < instanceId
                        && ChromeMultiInstancePersistentStore.readProfileType(id)
                                != SupportedProfileType.OFF_THE_RECORD) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException e) {
            return instanceId == 0;
        }
    }

    /**
     * Whether {@code instanceId} is a saved regular workspace. Chromium deletes a window for good
     * when it is closed with no tabs worth keeping. A workspace is kept instead, with its tabs,
     * storage and history, until the user deletes it from the Inactive list of the Workspaces
     * dialog. Incognito windows are not workspaces.
     */
    static boolean isRegularWorkspace(int instanceId) {
        if (!MultiWindowUtils.isMultiInstanceApi31Enabled()) return false;
        try {
            return ChromeMultiInstancePersistentStore.hasInstance(instanceId)
                    && ChromeMultiInstancePersistentStore.readProfileType(instanceId)
                            != SupportedProfileType.OFF_THE_RECORD;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Called for each saved window when Chromium cleans up its list of windows. Returns whether the
     * window is a regular workspace, which is kept even when it has no tabs. A workspace that an
     * older Rain build hid when it was closed is listed under Inactive again.
     */
    static boolean keepWorkspace(int instanceId) {
        if (!isRegularWorkspace(instanceId)) return false;
        if (ChromeMultiInstancePersistentStore.readMarkedForDeletion(instanceId)) {
            ChromeMultiInstancePersistentStore.writeMarkedForDeletion(instanceId, false);
        }
        return true;
    }

    /**
     * Leaves the workspaces out of Chromium's list of recently closed windows. A closed workspace
     * is listed under Inactive in the Workspaces dialog instead.
     */
    static List<InstanceInfo> withoutWorkspaces(List<InstanceInfo> instances) {
        List<InstanceInfo> result = new ArrayList<>();
        for (InstanceInfo info : instances) {
            if (!isRegularWorkspace(info.instanceId)) result.add(info);
        }
        return result;
    }

    /**
     * Called when a workspace is deleted for good. Its storage key is dropped, so a new workspace
     * that gets the same id starts with empty storage.
     */
    static void onWorkspaceDeleted(int instanceId) {
        SharedPreferences prefs = ContextUtils.getAppSharedPreferences();
        String key = prefs.getString(PREF_STORAGE_KEY_PREFIX + instanceId, null);
        SharedPreferences.Editor editor = prefs.edit().remove(PREF_STORAGE_KEY_PREFIX + instanceId);
        // The default storage (key "") belongs to the main workspace, which is never deleted.
        if (!TextUtils.isEmpty(key)) {
            Set<String> pending =
                    new HashSet<>(prefs.getStringSet(PREF_PENDING_ERASE, Collections.emptySet()));
            pending.add(key);
            editor.putStringSet(PREF_PENDING_ERASE, pending);
        }
        editor.commit();
        erasePendingWorkspaces();
    }

    /**
     * Whether {@code instanceId} is the main workspace: Workspace 1, which uses the browser's
     * default storage. It can't be deleted.
     */
    static boolean isMainWorkspace(int instanceId) {
        return "".equals(
                ContextUtils.getAppSharedPreferences()
                        .getString(PREF_STORAGE_KEY_PREFIX + instanceId, null));
    }

    /** Erases the cookies, site storage, cache and history of deleted workspaces. */
    private static void erasePendingWorkspaces() {
        if (!BrowserStartupController.getInstance().isFullBrowserStarted()) return;
        SharedPreferences prefs = ContextUtils.getAppSharedPreferences();
        Set<String> pending = prefs.getStringSet(PREF_PENDING_ERASE, Collections.emptySet());
        if (pending.isEmpty()) return;
        for (String key : new ArrayList<>(pending)) {
            if (!key.isEmpty()) RainWorkspacesJni.get().eraseWorkspaceData(key);
        }
        prefs.edit().remove(PREF_PENDING_ERASE).apply();
    }

    /** Creates the WebContents of a tab in the storage of the tab's workspace. */
    public static WebContents createWebContents(
            Tab tab, Profile profile, boolean initiallyHidden, boolean initializeRenderer) {
        return WebContentsFactory.createWebContents(
                profile, initiallyHidden, initializeRenderer, getStorageKey(tab));
    }

    /** Returns the history filter of the workspace that shows the history UI. */
    public static String getHistoryFilter(@Nullable Activity activity) {
        if (activity != null) {
            String filter =
                    IntentUtils.safeGetStringExtra(activity.getIntent(), EXTRA_HISTORY_FILTER);
            if (filter != null) return filter;
        }
        return HISTORY_TAG_PREFIX + getStorageKey(activity);
    }

    // ------------------------------------------------------------------- idle close

    /** Called when a browser window comes on screen. It doesn't close while it is on screen. */
    public static void onWindowStarted(Activity activity) {
        cancelCloseTimer(activity);
        erasePendingWorkspaces();
    }

    /**
     * Called when a browser window is in use. It becomes the workspace used last, and the other
     * workspaces that are off screen start their close timers.
     */
    public static void onWindowResumed(Activity activity) {
        cancelCloseTimer(activity);
        setActiveWorkspace(getStorageKey(activity));
        // Rain: snoozing inactive tabs, and deleting data if Rain was closed without Exit.
        org.chromium.chrome.browser.rain.RainTabSnoozer.start();
        org.chromium.chrome.browser.rain.RainExit.onWindowResumed(activity);
        int id = getWindowId(activity);
        if (id == TabWindowManager.INVALID_WINDOW_ID) return;
        sLastUsedWindowId = id;
        startCloseTimersOffScreen();
    }

    /** Called when a browser window goes off screen. */
    public static void onWindowStopped(Activity activity) {
        maybeStartCloseTimer(activity);
    }

    /**
     * Tells the browser which workspace is on screen, so address bar suggestions, new tab page
     * shortcuts and Recent tabs only show that workspace's history (see
     * rain_workspace_filter_android.cc). Waits for the browser to start if needed.
     */
    private static void setActiveWorkspace(String storageKey) {
        sActiveStorageKey = storageKey;
        BrowserStartupController startup = BrowserStartupController.getInstance();
        if (startup.isFullBrowserStarted()) {
            RainWorkspacesJni.get().setActiveWorkspace(storageKey);
            return;
        }
        if (sWaitingForStartup) return;
        sWaitingForStartup = true;
        startup.addStartupCompletedObserver(
                new BrowserStartupController.StartupCallback() {
                    @Override
                    public void onSuccess(
                            BrowserStartupController.StartupMetrics metrics) {
                        sWaitingForStartup = false;
                        if (sActiveStorageKey != null) {
                            RainWorkspacesJni.get().setActiveWorkspace(sActiveStorageKey);
                        }
                    }

                    @Override
                    public void onFailure() {
                        sWaitingForStartup = false;
                    }
                });
    }

    private static int getWindowId(Activity activity) {
        return TabWindowManagerSingleton.getInstance().getIdForWindow(activity);
    }

    private static Handler handler() {
        if (sHandler == null) sHandler = new Handler(Looper.getMainLooper());
        return sHandler;
    }

    private static int getIdleCloseSeconds() {
        int seconds =
                ContextUtils.getAppSharedPreferences()
                        .getInt(PREF_IDLE_CLOSE_SECONDS, DEFAULT_IDLE_CLOSE_SECONDS);
        for (int choice : IDLE_CLOSE_CHOICES) {
            if (choice == seconds) return seconds;
        }
        return DEFAULT_IDLE_CLOSE_SECONDS;
    }

    private static void startCloseTimersOffScreen() {
        for (Activity activity : ApplicationStatus.getRunningActivities()) {
            if (ApplicationStatus.getStateForActivity(activity) == ActivityState.STOPPED) {
                maybeStartCloseTimer(activity);
            }
        }
    }

    /** Starts the close timer of an off-screen workspace, unless it is the one used last. */
    private static void maybeStartCloseTimer(Activity activity) {
        if (!(activity instanceof ChromeTabbedActivity) || sCloseTimers.containsKey(activity)) {
            return;
        }
        if (!shouldCloseWhenIdle(activity)) return;
        int seconds = getIdleCloseSeconds();
        if (seconds == NEVER) return;
        Runnable close =
                () -> {
                    sCloseTimers.remove(activity);
                    closeIdleWorkspace(activity);
                };
        sCloseTimers.put(activity, close);
        handler().postDelayed(close, seconds * 1000L);
    }

    private static boolean shouldCloseWhenIdle(Activity activity) {
        if (activity.isFinishing()
                || activity.isDestroyed()
                || activity.isChangingConfigurations()) {
            return false;
        }
        int id = getWindowId(activity);
        // An incognito window isn't a workspace: closing it would lose its tabs.
        return id != TabWindowManager.INVALID_WINDOW_ID
                && id != sLastUsedWindowId
                && isRegularWorkspace(id);
    }

    private static void cancelCloseTimer(Activity activity) {
        Runnable close = sCloseTimers.remove(activity);
        if (close != null) handler().removeCallbacks(close);
    }

    /**
     * Closes an off-screen workspace like Close in the Workspaces dialog: it is kept, with its
     * tabs, storage and history, under Inactive.
     */
    private static void closeIdleWorkspace(Activity activity) {
        if (ApplicationStatus.getStateForActivity(activity) != ActivityState.STOPPED) return;
        if (!shouldCloseWhenIdle(activity)) return;
        MultiInstanceManager manager =
                ((ChromeTabbedActivity) activity).getMultiInstanceMangerForTesting();
        if (manager == null) return;
        manager.closeWindows(
                Collections.singletonList(getWindowId(activity)),
                CloseWindowAppSource.WINDOW_MANAGER);
    }

    /**
     * Deletes the cookies and site storage and/or the cache of every workspace that has its own
     * storage (Workspace 1 uses the default storage, which "Delete on exit" clears itself).
     */
    public static void clearWorkspaceStorage(boolean siteData, boolean cache) {
        Set<String> keys = new HashSet<>();
        for (Map.Entry<String, ?> entry : ContextUtils.getAppSharedPreferences().getAll().entrySet()) {
            if (entry.getKey().startsWith(PREF_STORAGE_KEY_PREFIX)
                    && entry.getValue() instanceof String
                    && !TextUtils.isEmpty((String) entry.getValue())) {
                keys.add((String) entry.getValue());
            }
        }
        for (String key : keys) {
            RainWorkspacesJni.get().clearWorkspaceStorage(key, siteData, cache);
        }
    }

    /** Adds the choice of when workspaces in the background close to Settings > Tabs. */
    public static void addIdleClosePreference(PreferenceFragmentCompat fragment) {
        Context context = fragment.getPreferenceManager().getContext();
        PreferenceCategory category = new PreferenceCategory(context);
        category.setTitle("Workspaces");
        category.setIconSpaceReserved(false);
        fragment.getPreferenceScreen().addPreference(category);

        String[] values = new String[IDLE_CLOSE_CHOICES.length];
        for (int i = 0; i < values.length; i++) values[i] = String.valueOf(IDLE_CLOSE_CHOICES[i]);

        ListPreference pref = new ListPreference(context);
        pref.setKey(PREF_IDLE_CLOSE_SECONDS);
        pref.setPersistent(false);
        pref.setIconSpaceReserved(false);
        pref.setTitle("Close workspaces in the background");
        pref.setDialogTitle("Close a workspace in the background");
        pref.setEntries(IDLE_CLOSE_NAMES);
        pref.setEntryValues(values);
        pref.setValue(String.valueOf(getIdleCloseSeconds()));
        pref.setSummaryProvider(
                (androidx.preference.Preference.SummaryProvider<ListPreference>)
                        p -> {
                            if (String.valueOf(NEVER).equals(p.getValue())) {
                                return "Never. Workspaces stay open until you close them.";
                            }
                            return p.getEntry()
                                    + " off screen. The workspace you used last stays open. A"
                                    + " closed workspace keeps its tabs, logins and history under"
                                    + " Inactive.";
                        });
        pref.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    ContextUtils.getAppSharedPreferences()
                            .edit()
                            .putInt(
                                    PREF_IDLE_CLOSE_SECONDS,
                                    Integer.parseInt(String.valueOf(newValue)))
                            .apply();
                    // Restart the timers with the new delay.
                    for (Activity activity : new ArrayList<>(sCloseTimers.keySet())) {
                        cancelCloseTimer(activity);
                    }
                    startCloseTimersOffScreen();
                    return true;
                });
        category.addPreference(pref);
    }

    @NativeMethods
    interface Natives {
        /** Erases the cookies, site storage, cache and history kept under {@code storageKey}. */
        void eraseWorkspaceData(@JniType("std::string") String storageKey);

        /** Shows only the history of the workspace with {@code storageKey} outside History. */
        void setActiveWorkspace(@JniType("std::string") String storageKey);

        /** Deletes the cookies and site storage and/or the cache kept under {@code storageKey}. */
        void clearWorkspaceStorage(
                @JniType("std::string") String storageKey, boolean siteData, boolean cache);
    }
}
