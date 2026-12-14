#!/usr/bin/env python3
# Workspaces: deleting a workspace, and opening a new one.
# Run from chromium/src (workspaces.sh runs it).
#
# Deleting a workspace (its X in the Inactive list of the Workspaces dialog)
# erases its cookies, site storage, cache and history (RainWorkspaces.java and
# rain_workspaces_android.cc). The main workspace (Workspace 1, which uses the
# browser's default storage) can't be deleted: it has no X.
#
# "New workspace" opens the workspace full screen. Chromium opens a new window
# next to the current one (split screen) whenever the phone supports split
# screen; Rain does that only when the current window is already in split screen.

import sys

failed = False
check_only = '--check' in sys.argv  # report what would change, write nothing


def patch(path, old, new, count=1):
    """Replaces `old` with `new` in `path`; `old` must occur `count` times."""
    global failed
    try:
        with open(path, encoding='utf-8') as f:
            text = f.read()
    except OSError as e:
        print(f'ERROR: {e}')
        failed = True
        return
    if new in text:
        print(f'already patched: {path}')
        return
    found = text.count(old)
    if found != count:
        print(f'ERROR: {path}: expected {count} match(es), found {found}:\n{old}\n')
        failed = True
        return
    if check_only:
        print(f'ok: {path}')
        return
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text.replace(old, new))
    print(f'patched: {path}')


MW = 'chrome/android/java/src/org/chromium/chrome/browser/multiwindow/'
UI = 'chrome/browser/ui/android/multiwindow/java/src/org/chromium/chrome/browser/multiwindow/'

# ------------------------------------------------------ new workspace full screen

patch(MW + 'MultiWindowUtils.java', '''        // Always open adjacently if the current activity is in multi-windowing mode.
        if (activity.isInMultiWindowMode()) return true;
''', '''        // Always open adjacently if the current activity is in multi-windowing mode.
        if (activity.isInMultiWindowMode()) return true;
        // Rain: otherwise a new workspace opens full screen, not in split screen.
        if (true) return false;
''')

# ------------------------------------------------ the main workspace is kept

patch(MW + 'MultiInstanceManagerApi31.java', '''        if (RainWorkspaces.isRegularWorkspace(instanceId)) {
            return source == CloseWindowAppSource.WINDOW_MANAGER''',
      '''        if (RainWorkspaces.isRegularWorkspace(instanceId)) {
            // The main workspace (Workspace 1) is never deleted.
            if (RainWorkspaces.isMainWorkspace(instanceId)) return false;
            return source == CloseWindowAppSource.WINDOW_MANAGER''')

F = UI + 'InstanceSwitcherCoordinator.java'
patch(F, '''    // Rain: a closed workspace is kept, with its tabs, and listed under Inactive.
    private void rainAddInactiveItem(int instanceId) {''',
      '''    /**
     * Rain: whether {@code instanceId} is the main workspace (Workspace 1, which uses the
     * browser's default storage). It can't be deleted. (Same check as
     * RainWorkspaces.isMainWorkspace(), which this module can't see.)
     */
    static boolean rainIsMainWorkspace(int instanceId) {
        return "".equals(
                org.chromium.base.ContextUtils.getAppSharedPreferences()
                        .getString("rain_ws_storage_key_" + instanceId, null));
    }

    // Rain: a closed workspace is kept, with its tabs, and listed under Inactive.
    private void rainAddInactiveItem(int instanceId) {''')

# The main workspace has no X in the Inactive list.
patch(UI + 'InstanceSwitcherItemViewBinder.java', '''            ImageView closeButton = view.findViewById(R.id.close_button);
            closeButton.setVisibility(View.VISIBLE);''',
      '''            ImageView closeButton = view.findViewById(R.id.close_button);
            // Rain: the main workspace can't be deleted, so it has no X.
            closeButton.setVisibility(
                    InstanceSwitcherCoordinator.rainIsMainWorkspace(
                                    model.get(InstanceSwitcherItemProperties.INSTANCE_ID))
                            ? View.INVISIBLE
                            : View.VISIBLE);''')

# ----------------------------------------------- erasing a deleted workspace

patch('chrome/android/BUILD.gn',
      '''      "java/src/org/chromium/chrome/browser/tab/tab_restore/HistoricalTabSaverImpl.java",
''', '''      "java/src/org/chromium/chrome/browser/tab/tab_restore/HistoricalTabSaverImpl.java",
      "java/src/org/chromium/chrome/browser/multiwindow/RainWorkspaces.java",
''')
patch('chrome/browser/android/BUILD.gn', '''      "historical_tab_saver.cc",
''', '''      "historical_tab_saver.cc",
      "rain_workspaces_android.cc",
''')

if failed:
    sys.exit('delete_workspaces.py: some patches did not apply')
