#!/usr/bin/env python3
# Rain Browser: Exit in the app menu, and Settings > Privacy and security > "Delete on exit"
# (RainExit.java). Run from chromium/src (delete_on_exit.sh runs it).

import sys


def patch(path, old, new, marker):
    with open(path, encoding='utf-8') as f:
        text = f.read()
    if marker in text:
        print(f'already patched: {path}')
        return
    count = text.count(old)
    if count != 1:
        sys.exit(f'{path}: expected 1 match, found {count}: {old[:80]!r}')
    text = text.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f'patched: {path}')


RE = 'org.chromium.chrome.browser.rain.RainExit'

patch('chrome/android/chrome_java_sources.gni',
      '  "java/src/org/chromium/chrome/browser/multiwindow/MultiWindowUtils.java",\n',
      '  "java/src/org/chromium/chrome/browser/multiwindow/MultiWindowUtils.java",\n'
      '  "java/src/org/chromium/chrome/browser/rain/RainExit.java",\n',
      'rain/RainExit.java')

patch('chrome/android/java/res/values/ids.xml',
      '</resources>\n',
      '    <item type="id" name="rain_exit_menu_id" />\n</resources>\n',
      'name="rain_exit_menu_id"')

# Settings > Privacy and security > Delete on exit.
patch('chrome/android/java/src/org/chromium/chrome/browser/privacy/settings/PrivacySettings.java',
      '        SettingsUtils.addPreferencesFromResource(this, R.xml.privacy_preferences);\n',
      '        SettingsUtils.addPreferencesFromResource(this, R.xml.privacy_preferences);\n'
      f'        // Rain: what to delete on exit.\n        {RE}.addPreferences(this);\n',
      f'{RE}.addPreferences(this);')

# "Exit" in every app menu (regular, incognito, tab switcher), below Settings.
MENU = ('chrome/android/java/src/org/chromium/chrome/browser/tabbed_mode/'
        'TabbedAppMenuPropertiesDelegate.java')
with open(MENU, encoding='utf-8') as f:
    menu = f.read()
if 'R.id.rain_exit_menu_id,' in menu:
    print(f'already patched: {MENU}')
else:
    settings = '        modelList.add(buildSettingsItem());\n'
    if menu.count(settings) < 1:
        sys.exit(f'{MENU}: Settings item not found')
    menu = menu.replace(settings, settings + f'''
        // Rain: Exit
        modelList.add(
                {RE}.labelMenuItem(
                        new ListItem(
                                AppMenuHandler.AppMenuItemType.STANDARD,
                                AppMenuItemUtils.buildModelForStandardMenuItem(
                                        mContext,
                                        getAppMenuItemTheme(),
                                        R.id.rain_exit_menu_id,
                                        R.string.menu_settings,
                                        shouldShowIconBeforeItem()
                                                ? R.drawable.ic_exit_to_app_white_24dp
                                                : Resources.ID_NULL,
                                        isMenuIconAtStart())),
                        mContext));
''')
    with open(MENU, 'w', encoding='utf-8') as f:
        f.write(menu)
    print(f'patched: {MENU}')

CTA = 'chrome/android/java/src/org/chromium/chrome/browser/ChromeTabbedActivity.java'
patch(CTA,
      '''        final Tab currentTab = getActivityTab();
        boolean currentTabIsNtp = isTabNtp(currentTab);
        if (id == R.id.new_tab_menu_id) {
''',
      f'''        final Tab currentTab = getActivityTab();
        boolean currentTabIsNtp = isTabNtp(currentTab);
        // Rain: Exit.
        if (id == R.id.rain_exit_menu_id) {{
            {RE}.exit(this);
            return true;
        }}
        if (id == R.id.new_tab_menu_id) {{
''',
      f'{RE}.exit(this);')

# Back on the last page exits (or asks) when "Ask before exiting" or "Auto-clear on exit" is on.
patch(CTA,
      '''            MinimizeAppAndCloseTabBackPressHandler.record(MinimizeAppAndCloseTabType.MINIMIZE_APP);
            moveTaskToBack(true);
''',
      f'''            MinimizeAppAndCloseTabBackPressHandler.record(MinimizeAppAndCloseTabType.MINIMIZE_APP);
            // Rain: exit instead of going to the background, if picked.
            if ({RE}.onBackLeavesRain(this)) return true;
            moveTaskToBack(true);
''',
      f'            if ({RE}.onBackLeavesRain(this)) return true;\n            moveTaskToBack(true);')
patch(CTA,
      '''        if (minimizeApp) {
            if (shouldCloseTab) {
''',
      f'''        // Rain: exit instead of going to the background, if picked.
        if (minimizeApp && {RE}.onBackLeavesRain(this)) return true;
        if (minimizeApp) {{
            if (shouldCloseTab) {{
''',
      f'if (minimizeApp && {RE}.onBackLeavesRain(this)) return true;')
