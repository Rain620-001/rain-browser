#!/usr/bin/env python3
# Workspaces, stage 5: workspaces in the background close by themselves.
# Run from chromium/src (workspaces.sh runs it).
#
# A workspace that is off screen, and isn't the one used last, closes after the
# delay picked in Settings > Tabs > "Close workspaces in the background" (10
# seconds by default, or never). It closes like Close in the Workspaces dialog,
# so it keeps its tabs, storage and history under Inactive (keep_workspaces.py).
# The timers are in RainWorkspaces.java; this file hooks them up.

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


RW = 'org.chromium.chrome.browser.multiwindow.RainWorkspaces'

# ------------------------------------------- the browser window's lifecycle

F = 'chrome/android/java/src/org/chromium/chrome/browser/ChromeTabbedActivity.java'

patch(F, '''    public void onStartWithNative() {
''', f'''    public void onStartWithNative() {{
        // Rain: a workspace on screen doesn't close.
        {RW}.onWindowStarted(this);
''')
patch(F, '''        super.onResumeWithNative();

        DefaultBrowserPromoUtils.getInstance().maybeRecordDeepLinkOutcome();''',
      f'''        super.onResumeWithNative();
        // Rain: this is now the workspace used last; the ones off screen start closing.
        {RW}.onWindowResumed(this);

        DefaultBrowserPromoUtils.getInstance().maybeRecordDeepLinkOutcome();''')
patch(F, '''    public void onStopWithNative() {
        super.onStopWithNative();
''', f'''    public void onStopWithNative() {{
        super.onStopWithNative();
        // Rain: a workspace off screen closes after a while, unless it is the one used last.
        {RW}.onWindowStopped(this);
''')

# ------------------------------------------------------------ Settings > Tabs

F = ('chrome/android/features/tab_ui/java/src/org/chromium/chrome/browser/'
     'tasks/tab_management/TabsSettings.java')
patch(F, '''        SettingsUtils.addPreferencesFromResource(this, R.xml.tabs_settings);
''', f'''        SettingsUtils.addPreferencesFromResource(this, R.xml.tabs_settings);
        // Rain: when workspaces in the background close.
        {RW}.addIdleClosePreference(this);
''')

if failed:
    sys.exit('idle_close.py: some patches did not apply')
