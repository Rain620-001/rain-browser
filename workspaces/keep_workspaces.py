#!/usr/bin/env python3
# Workspaces, stage 4: a closed workspace keeps its tabs, storage and history.
# Run from chromium/src (workspaces.sh runs it).
#
# Chromium keeps the tabs of a window that is closed with tabs worth keeping,
# and lists it under Inactive in the window manager. But it deletes a window for
# good when it is closed with no tabs, or only a new tab page, when the last tab
# is closed, or when there are more than 25 inactive windows. For a workspace
# that would also drop its storage key, so its logins would be lost.
#
# With this patch a regular workspace is only deleted from the Inactive list of
# the Workspaces dialog (its X button, which asks first). Every other way of
# closing it (Close in the dialog, swiping it away in Recents, closing its last
# tab) keeps it under Inactive, where tapping it opens it again with its tabs,
# in its own storage. Incognito windows work as before.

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

# ------------------------------------------------- keep workspaces when closed

F = MW + 'MultiInstanceManagerApi31.java'

# Only the Inactive list of the Workspaces dialog deletes a workspace: that is
# the one place an instance with no live task is closed from the window manager.
patch(F, '''    private static boolean shouldPermanentlyDeleteWindow(
            int instanceId, @CloseWindowAppSource int source) {
        return isPermanentClosureSource(source) || !hasRestorableRegularTabs(instanceId);''',
      '''    private static boolean shouldPermanentlyDeleteWindow(
            int instanceId, @CloseWindowAppSource int source) {
        // Rain: closing a workspace keeps it, with its tabs, storage and history, under Inactive.
        // It is deleted only from the Inactive list of the Workspaces dialog.
        if (RainWorkspaces.isRegularWorkspace(instanceId)) {
            return source == CloseWindowAppSource.WINDOW_MANAGER
                    && ChromeMultiInstancePersistentStore.readTaskId(instanceId) == INVALID_TASK_ID;
        }
        return isPermanentClosureSource(source) || !hasRestorableRegularTabs(instanceId);''')

# A closed workspace is listed under Inactive right away instead of being hidden
# ("marked for deletion" windows only show up in Recent tabs).
patch(F, '''            boolean markedForDeletion =
                    !isShortcutOrMenu || MultiWindowUtils.isNewStartupWindowPolicyEnabled();''',
      '''            // Rain: a closed workspace stays in the Workspaces dialog, under Inactive.
            boolean rainWorkspace = RainWorkspaces.isRegularWorkspace(instanceId);
            boolean markedForDeletion =
                    !rainWorkspace
                            && (!isShortcutOrMenu
                                    || MultiWindowUtils.isNewStartupWindowPolicyEnabled());''')
patch(F, '''            if (markedForDeletion) {
                ChromeMultiInstancePersistentStore.removeTaskId(instanceId);
            }''', '''            if (markedForDeletion || rainWorkspace) {
                ChromeMultiInstancePersistentStore.removeTaskId(instanceId);
            }''')

# The cleanup that runs whenever the window list is read deletes windows with no
# tabs and no live task, and the oldest inactive windows past 25. It leaves
# workspaces alone.
patch(F, '''        for (int i : MultiWindowUtils.getPersistedInstanceIds(PersistedInstanceType.ANY)) {
            // Remove persistent data for unrecoverable instances.
            if (!MultiWindowUtils.isRestorableInstance(appTaskIds, i)) {''',
      '''        for (int i : MultiWindowUtils.getPersistedInstanceIds(PersistedInstanceType.ANY)) {
            // Rain: a workspace is kept, even with no tabs, until the user deletes it.
            boolean rainKeep = RainWorkspaces.keepWorkspace(i);
            // Remove persistent data for unrecoverable instances.
            if (!rainKeep && !MultiWindowUtils.isRestorableInstance(appTaskIds, i)) {''')
patch(F, '''                if (ChromeMultiInstancePersistentStore.readTaskId(i) == INVALID_TASK_ID) {
                    inactiveInstances.add(i);''',
      '''                if (!rainKeep
                        && ChromeMultiInstancePersistentStore.readTaskId(i) == INVALID_TASK_ID) {
                    inactiveInstances.add(i);''')

# Closed workspaces are not "recently closed windows" in Recent tabs: they are
# under Inactive in the Workspaces dialog. (Recent tabs would also delete them
# when its list is cleared or full.)
patch(F, '''        return getInstanceInfo(instanceType, /* includeDeleted= */ true);''',
      '''        // Rain: closed workspaces are listed under Inactive in the Workspaces dialog instead.
        return RainWorkspaces.withoutWorkspaces(
                getInstanceInfo(instanceType, /* includeDeleted= */ true));''')
patch(F, '''            if (!hasRestorableRegularTabs(instanceId)) {
                continue;
            }''', '''            if (!hasRestorableRegularTabs(instanceId)
                    || RainWorkspaces.isRegularWorkspace(instanceId)) {
                continue;
            }''')

# A window whose tabs are loaded without an activity is deleted when its last
# tab goes away. Keep workspaces.
F = MW + 'MultiInstanceHeadlessTabModelObserver.java'
patch(F, '''        if (totalCount == 0) {
            MultiWindowUtils.removeInstanceInfo(''',
      '''        // Rain: a workspace is kept, even with no tabs, until the user deletes it.
        if (totalCount == 0 && !RainWorkspaces.isRegularWorkspace(mWindowId)) {
            MultiWindowUtils.removeInstanceInfo(''')

# ------------------------------------------------------ the Workspaces dialog

F = UI + 'InstanceSwitcherCoordinator.java'

# Closing an open workspace loses nothing, so it doesn't ask (an incognito window
# still does). Deleting an inactive workspace always asks.
patch(F, '''    private static boolean canSkipConfirm(InstanceInfo item) {
        // Unrestorable, invisible instance can be deleted without confirmation.''',
      '''    private static boolean canSkipConfirm(InstanceInfo item) {
        // Rain: closing an open workspace keeps it, with its tabs, under Inactive, so there is
        // nothing to confirm (an incognito window still asks). Deleting an inactive workspace
        // always asks.
        if (item.taskId == INVALID_TASK_ID) return false;
        if (item.tabCount > 0 || item.incognitoTabCount == 0) return true;
        // Unrestorable, invisible instance can be deleted without confirmation.''')

# The X of an inactive workspace deletes it. (The workspace strings are English.)
patch(F, '''        positiveButton.setText(res.getString(R.string.close));
''', '''        positiveButton.setText(res.getString(R.string.close));
        // Rain: closing an inactive workspace deletes it, with its tabs, logins and history.
        if (item.taskId == INVALID_TASK_ID) {
            ((TextView) dialog.findViewById(R.id.title))
                    .setText("Delete " + UiUtils.getItemTitle(mContext, item) + "?");
            messageView.setText("You can't get its tabs, logins or history back after this.");
            positiveButton.setText(res.getString(R.string.delete));
            dialog.findViewById(R.id.no_more_check).setVisibility(View.GONE);
        }
''')

# No "Close workspaces" for a selection of inactive workspaces: they are deleted
# one at a time, with the X button, which asks first.
patch(F, '''        if (mSelectedItems.size() >= 2) {
            menuItems.add(buildSimpleMenuItem(R.string.instance_switcher_close_windows));
        } else if (mSelectedItems.size() == 1) {''',
      '''        // Rain: inactive workspaces are deleted one at a time, with their X button, which asks
        // first.
        if (!mIsInactiveListShowing && mSelectedItems.size() >= 2) {
            menuItems.add(buildSimpleMenuItem(R.string.instance_switcher_close_windows));
        } else if (!mIsInactiveListShowing && mSelectedItems.size() == 1) {''')

# A workspace closed from the dialog moves to the Inactive list right away.
patch(F, '''    private @Nullable InstanceInfo mItemToDelete;
''', '''    private @Nullable InstanceInfo mItemToDelete;
    // Rain: the workspaces listed, so a closed one can move to the Inactive list.
    private final java.util.HashMap<Integer, InstanceInfo> mRainItems = new java.util.HashMap<>();
''')
patch(F, '''    private PropertyModel generateListItem(InstanceInfo item) {
''', '''    private PropertyModel generateListItem(InstanceInfo item) {
        mRainItems.put(item.instanceId, item);
''')
patch(F, '''            mSelectedItems.remove(instanceId);
            updateActionButtons();
            removeItemFromModelList(''', '''            mSelectedItems.remove(instanceId);
            updateActionButtons();
            if (!mIsInactiveListShowing) rainAddInactiveItem(instanceId);
            removeItemFromModelList(''')
patch(F, '''    private void removeItemFromModelList(int instanceId, ModelList list) {
''', '''    // Rain: a closed workspace is kept, with its tabs, and listed under Inactive.
    private void rainAddInactiveItem(int instanceId) {
        InstanceInfo info = mRainItems.get(instanceId);
        if (info == null || info.type == InstanceInfo.Type.CURRENT) return;
        // An incognito window is not kept.
        if (info.tabCount == 0 && info.incognitoTabCount > 0) return;
        InstanceInfo closed =
                new InstanceInfo(
                        info.instanceId,
                        INVALID_TASK_ID,
                        InstanceInfo.Type.OTHER,
                        info.url,
                        info.title,
                        info.customTitle,
                        info.tabCount,
                        /* incognitoTabCount= */ 0,
                        /* isIncognitoSelected= */ false,
                        info.lastAccessedTime,
                        System.currentTimeMillis());
        mInactiveModelList.add(0, new ListItem(TYPE_INSTANCE, generateListItem(closed)));
    }

    private void removeItemFromModelList(int instanceId, ModelList list) {
''')

if failed:
    sys.exit('keep_workspaces.py: some patches did not apply')
