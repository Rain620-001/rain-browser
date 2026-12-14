#!/bin/bash
# Workspaces: every regular window is a named workspace.
# Workspaces run side by side as separate Android tasks. They all use the same
# profile, so extensions are shared. Each workspace keeps its own cookies, site
# storage and history (storage_history.py). A closed workspace keeps all of that
# and its tabs under Inactive until it is deleted (keep_workspaces.py). A workspace
# in the background closes by itself after a delay set in Settings > Tabs
# (idle_close.py). Deleting a workspace erases its data; the main workspace
# can't be deleted (delete_workspaces.py). Run from chromium/src (patch.sh
# sources it).

MW=chrome/android/java/src/org/chromium/chrome/browser/multiwindow
MENU=chrome/android/java/src/org/chromium/chrome/browser/tabbed_mode/TabbedAppMenuPropertiesDelegate.java
GRD=chrome/browser/ui/android/strings/android_chrome_strings.grd

cp $SCRIPT_DIR/workspaces/RainWorkspaces.java $MW/
cp $SCRIPT_DIR/workspaces/rain_workspaces_android.cc chrome/browser/android/
cp $SCRIPT_DIR/workspaces/rain_workspace_filter_android.cc chrome/browser/android/
sed -i 's|^\( *\)"java/src/org/chromium/chrome/browser/multiwindow/MultiWindowUtils.java",$|&\n\1"java/src/org/chromium/chrome/browser/multiwindow/RainWorkspaces.java",|' chrome/android/chrome_java_sources.gni

# Bring back the window manager (Chromium 158 hides it) and always show it in the app menu.
# (Done in Java so the native library doesn't need relinking.)
sed -i 's|return ChromeFeatureList.isEnabled(ChromeFeatureList.IN_APP_WINDOW_MANAGER_DEPRECATION)|return false|' $MW/MultiWindowUtils.java
sed -i '/public static boolean shouldShowManageWindowsMenu() {/,/^    }/ s|return getInstanceCount(PersistedInstanceType.ANY) > 1;|return isMultiInstanceApi31Enabled();|' $MW/MultiWindowUtils.java

# Allow "New workspace" on phones, not only in split screen.
sed -i '/public boolean shouldShowNewWindow() {/,/^    }/ s|^\( *\)// On phones, show the menu only when in split-screen.*$|\1if (true) return true;|' $MENU

# Show the current workspace's name in the app menu.
sed -i 's|modelList.add(buildManageWindowsItem());|modelList.add(org.chromium.chrome.browser.multiwindow.RainWorkspaces.labelMenuItem(buildManageWindowsItem(), mContext));|' $MENU

# Name new regular windows "Workspace N".
sed -i 's|ChromeMultiInstancePersistentStore.writeProfileType(instanceId, profileType);|&\n        RainWorkspaces.maybeAssignDefaultName(instanceId, profileType);|' $MW/MultiInstanceManagerApi31.java

# Keep inactive workspaces instead of deleting them after 6 months.
sed -i 's|if (isOlderThanSixMonths(lastAccessedTime)|if (false \&\& isOlderThanSixMonths(lastAccessedTime)|' $MW/MultiInstanceManagerApi31.java

# No "Move to other workspace": a tab keeps the cookies of the workspace it was opened in.
sed -i '/public boolean isMoveToOtherWindowSupported(/,/{$/{/{$/a\        if (true) return false;
}' $MW/MultiWindowUtils.java
sed -i 's|^\( *\)protected boolean shouldShowMoveToOtherWindow() {$|&\n\1    if (true) return false;|' $MENU

# Tapping a workspace in the Workspaces dialog opens it. (Selecting still works after "Select all".)
ISC=chrome/browser/ui/android/multiwindow/java/src/org/chromium/chrome/browser/multiwindow/InstanceSwitcherCoordinator.java
sed -i 's|^\( *\)selectInstance(item);$|\1if (mSelectedItems.isEmpty()) {\n\1    dismissDialog(DialogDismissalCause.ACTION_ON_CONTENT);\n\1    if (item.type != InstanceInfo.Type.CURRENT) mDelegate.openInstance(item.instanceId);\n\1    return;\n\1}\n&|' $ISC

# Strings: "window" becomes "workspace".
rain_ws_str() { sed -i "/<message name=\"$1\"/,/<\/message>/ s|$2|$3|" $GRD; }
rain_ws_str IDS_MENU_NEW_WINDOW "New window" "New workspace"
rain_ws_str IDS_MENU_MOVE_TO_OTHER_WINDOW "Move to other window" "Move to other workspace"
rain_ws_str IDS_MENU_MOVE_TAB_TO_OTHER_WINDOW "Move tab to another window" "Move tab to workspace"
rain_ws_str IDS_MENU_MOVE_GROUP_TO_OTHER_WINDOW "Move group to another window" "Move group to workspace"
rain_ws_str IDS_MENU_MANAGE_ALL_WINDOWS "Manage windows" "Workspaces"
rain_ws_str IDS_MENU_NAME_WINDOW "Name window" "Name workspace"
rain_ws_str IDS_INSTANCE_SWITCHER_HEADER "Manage windows" "Workspaces"
rain_ws_str IDS_INSTANCE_SWITCHER_NAME_WINDOW_CONFIRM_HEADER "Name this window" "Name this workspace"
rain_ws_str IDS_INSTANCE_SWITCHER_CLOSE_WINDOW "Close window" "Close workspace"
rain_ws_str IDS_INSTANCE_SWITCHER_CLOSE_WINDOWS "Close windows" "Close workspaces"
rain_ws_str IDS_INSTANCE_SWITCHER_CLOSE_CONFIRM_HEADER "Close window?" "Close workspace?"
rain_ws_str IDS_INSTANCE_SWITCHER_CLOSE_CONFIRM_HEADER_CURRENT "Close your current window?" "Close your current workspace?"
rain_ws_str IDS_INSTANCE_SWITCHER_ENTRY_EMPTY_WINDOW "Empty window" "Empty workspace"
rain_ws_str IDS_INSTANCE_SWITCHER_NO_INACTIVE_WINDOWS "No inactive windows" "No inactive workspaces"
rain_ws_str IDS_INSTANCE_SWITCHER_WINDOWS_SELECTED_HEADER " Window Selected" " Workspace Selected"
rain_ws_str IDS_INSTANCE_SWITCHER_WINDOWS_SELECTED_HEADER " Windows Selected" " Workspaces Selected"
rain_ws_str IDS_MAX_NUMBER_OF_WINDOWS_INSTANCE_SWITCHER_ACTIVE_TAB "open a new window, reduce the total number of active windows" "open a new workspace, reduce the total number of active workspaces"
rain_ws_str IDS_MAX_NUMBER_OF_WINDOWS_INSTANCE_SWITCHER_INACTIVE_TAB "restore a new window, reduce the total number of active windows" "restore a workspace, reduce the total number of active workspaces"
rain_ws_str IDS_MAX_NUMBER_OF_WINDOWS_INSTANCE_SWITCHER_INACTIVE_TAB " Inactive windows are deleted after 6 months." ""
rain_ws_str IDS_MULTI_INSTANCE_CREATION_LIMIT_MESSAGE_TOAST " windows. Close a window to continue." " workspaces. Close a workspace to continue."
rain_ws_str IDS_INSTANCE_LAST_ACCESSED_CURRENT "Current window" "Current"
# The X of an inactive workspace deletes it (keep_workspaces.py).
rain_ws_str IDS_INSTANCE_SWITCHER_ITEM_CLOSE_CONTENT_DESCRIPTION "Close " "Delete "
unset -f rain_ws_str

# Each workspace keeps its own cookies, site storage and history.
python3 $SCRIPT_DIR/workspaces/storage_history.py || exit 1

# A closed workspace keeps its tabs, storage and history until it is deleted.
python3 $SCRIPT_DIR/workspaces/keep_workspaces.py || exit 1

# A workspace in the background closes after a delay set in Settings > Tabs (10 seconds by default).
python3 $SCRIPT_DIR/workspaces/idle_close.py || exit 1

# Deleting a workspace erases its data; Workspace 1 can't be deleted. New workspaces open full screen.
python3 $SCRIPT_DIR/workspaces/delete_workspaces.py || exit 1

# Address bar suggestions, new tab page shortcuts and Recent tabs only show the workspace's own history.
python3 $SCRIPT_DIR/workspaces/isolate_history.py || exit 1
