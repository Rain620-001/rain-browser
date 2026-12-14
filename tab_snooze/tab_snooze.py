#!/usr/bin/env python3
# Rain Browser: snoozing tabs to save memory (RainTabSnoozer.java).
# "Snooze tab" in a tab's long-press menu in the tab switcher, and
# Settings > Tabs > "Snooze inactive tabs". Run from chromium/src (tab_snooze.sh runs it).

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


RTS = 'org.chromium.chrome.browser.rain.RainTabSnoozer'

patch('chrome/android/chrome_java_sources.gni',
      '  "java/src/org/chromium/chrome/browser/multiwindow/MultiWindowUtils.java",\n',
      '  "java/src/org/chromium/chrome/browser/multiwindow/MultiWindowUtils.java",\n'
      '  "java/src/org/chromium/chrome/browser/rain/RainTabSnoozer.java",\n',
      'rain/RainTabSnoozer.java')

patch('chrome/android/java/res/values/ids.xml',
      '</resources>\n',
      '    <item type="id" name="rain_snooze_tab" />\n</resources>\n',
      'name="rain_snooze_tab"')

# Settings > Tabs > Memory > Snooze inactive tabs (after the workspaces setting, idle_close.py).
patch('chrome/android/features/tab_ui/java/src/org/chromium/chrome/browser/tasks/'
      'tab_management/TabsSettings.java',
      '        SettingsUtils.addPreferencesFromResource(this, R.xml.tabs_settings);\n',
      '        SettingsUtils.addPreferencesFromResource(this, R.xml.tabs_settings);\n'
      f'        // Rain: snoozing inactive tabs.\n        {RTS}.addPreference(this);\n',
      f'{RTS}.addPreference(this);')

# The tab switcher's long-press menu.
MENU = ('chrome/android/features/tab_ui/java/src/org/chromium/chrome/browser/tasks/'
        'tab_management/TabGridContextMenuCoordinator.java')
patch(MENU,
      '            } else if (menuId == R.id.mute_site) {\n',
      '            } else if (menuId == org.chromium.chrome.R.id.rain_snooze_tab) {\n'
      f'                {RTS}.snooze(tab);\n'
      '            } else if (menuId == R.id.mute_site) {\n',
      f'{RTS}.snooze(tab);')
patch(MENU,
      '        itemList.add(buildMuteUnmuteSiteItem(tab, isIncognito));\n',
      f'''        // Rain: snooze a tab that isn't on screen, to free its memory.
        if ({RTS}.canSnooze(tab)) {{
            itemList.add(
                    new ListItemBuilder()
                            .withTitle("Snooze tab")
                            .withMenuId(org.chromium.chrome.R.id.rain_snooze_tab)
                            .withStartIconRes(org.chromium.chrome.R.drawable.ic_schedule_fill_24dp)
                            .withIsIncognito(isIncognito)
                            .build());
        }}

        itemList.add(buildMuteUnmuteSiteItem(tab, isIncognito));
''',
      f'if ({RTS}.canSnooze(tab)) {{')
