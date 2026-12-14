#!/usr/bin/env python3
# Rain Browser: "Keep site data" switch at the bottom of Settings > Site settings.
# When on, the default for persistent storage becomes "allow", so every site's data is
# only removed when the user clears it, never to free up space. When off, Chromium decides
# per site again (installed, bookmarked or often-used sites get it).
# Run from chromium/src by patch.sh.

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


SITE_SETTINGS = ('components/browser_ui/site_settings/android/java/src/org/chromium/'
                 'components/browser_ui/site_settings/SiteSettings.java')

patch(SITE_SETTINGS,
      '        configurePreferences();\n',
      '        configurePreferences();\n'
      '        rainAddKeepSiteDataSwitch();\n',
      'rainAddKeepSiteDataSwitch();\n')

patch(SITE_SETTINGS,
      '    @Override\n    public void onStart() {\n',
      '''    // Rain: "Keep site data" switch. When on, every site gets persistent storage, so its data
    // is only removed when the user clears it, never to free up space.
    private void rainAddKeepSiteDataSwitch() {
        BrowserContextHandle browserContextHandle =
                getSiteSettingsDelegate().getBrowserContextHandle();
        ChromeSwitchPreference keepSiteData =
                new ChromeSwitchPreference(getPreferenceManager().getContext());
        keepSiteData.setKey("rain_keep_site_data");
        keepSiteData.setTitle("Keep site data");
        keepSiteData.setSummary(
                "Sites keep their saved data until you clear it, even when your device is low on"
                        + " space");
        keepSiteData.setPersistent(false);
        keepSiteData.setChecked(
                WebsitePreferenceBridge.getDefaultContentSetting(
                                browserContextHandle,
                                org.chromium.components.content_settings.ContentSettingsType
                                        .PERSISTENT_STORAGE)
                        == ContentSetting.ALLOW);
        keepSiteData.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    WebsitePreferenceBridge.setDefaultContentSetting(
                            browserContextHandle,
                            org.chromium.components.content_settings.ContentSettingsType
                                    .PERSISTENT_STORAGE,
                            (boolean) newValue ? ContentSetting.ALLOW : ContentSetting.ASK);
                    return true;
                });
        getPreferenceScreen().addPreference(keepSiteData);
    }

    @Override
    public void onStart() {
''',
      'private void rainAddKeepSiteDataSwitch() {')
