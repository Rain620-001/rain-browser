#!/usr/bin/env python3
# Rain Browser: picture, GIF or video background for the new tab page.
# - Settings > Homepage gets "New tab page background", which opens RainNtpBackgroundActivity.
# - The new tab page shows the background behind its content.
# Run from chromium/src by ntp_background.sh.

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


FEED = 'chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/'

# Build: compile the two new classes with the rest of the feed code.
patch('chrome/android/feed/feed_java_sources.gni',
      '  "//chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/FeedSurfaceCoordinator.java",\n',
      '  "//chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/FeedSurfaceCoordinator.java",\n'
      '  "//chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/RainNtpBackground.java",\n'
      '  "//chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/RainNtpBackgroundActivity.java",\n',
      'RainNtpBackground.java')

# New tab page: put the background behind the content and keep the content see-through while
# a background is shown. The page's own color is remembered so it comes back when the
# background is removed.
patch(FEED + 'FeedSurfaceCoordinator.java',
      '    private final FrameLayout mRootView;\n',
      '    private final FrameLayout mRootView;\n'
      '    // Rain: whether a background from Settings > Homepage is shown, and the color the page\n'
      '    // uses without one.\n'
      '    private boolean mRainNtpBackground;\n'
      '    private int mRainBackgroundColor;\n',
      'private boolean mRainNtpBackground;')

patch(FEED + 'FeedSurfaceCoordinator.java',
      '            mRootView.addView(mRecyclerView);\n        }\n',
      '            mRootView.addView(mRecyclerView);\n        }\n'
      '        // Rain: picture or video background chosen in Settings > Homepage.\n'
      '        mRainBackgroundColor = mDefaultBackgroundColor;\n'
      '        mRainNtpBackground =\n'
      '                RainNtpBackground.attach(\n'
      '                        mRootView,\n'
      '                        rainShown -> {\n'
      '                            mRainNtpBackground = rainShown;\n'
      '                            setBackgroundColor(mRainBackgroundColor);\n'
      '                        });\n',
      'RainNtpBackground.attach(')

patch(FEED + 'FeedSurfaceCoordinator.java',
      '    private void setBackgroundColor(@ColorInt int backgroundColor) {\n',
      '    private void setBackgroundColor(@ColorInt int backgroundColor) {\n'
      '        mRainBackgroundColor = backgroundColor;\n'
      '        if (mRainNtpBackground) backgroundColor = Color.TRANSPARENT;\n',
      'mRainBackgroundColor = backgroundColor;')

# Settings > Homepage: entry that opens the picker and crop screen.
patch('chrome/android/java/src/org/chromium/chrome/browser/homepage/settings/HomepageSettings.java',
      '        SettingsUtils.addPreferencesFromResource(this, R.xml.homepage_preferences);\n',
      '''        SettingsUtils.addPreferencesFromResource(this, R.xml.homepage_preferences);

        // Rain: picture, GIF or video background for the new tab page.
        Preference rainNtpBackground = new Preference(getPreferenceManager().getContext());
        rainNtpBackground.setKey("rain_ntp_background");
        rainNtpBackground.setTitle("New tab page background");
        rainNtpBackground.setSummary("Use a picture, GIF or video, and crop it to fit");
        rainNtpBackground.setOnPreferenceClickListener(
                rainPreference -> {
                    startActivity(
                            new android.content.Intent(
                                    getPreferenceManager().getContext(),
                                    org.chromium.chrome.browser.feed.RainNtpBackgroundActivity
                                            .class));
                    return true;
                });
        getPreferenceScreen().addPreference(rainNtpBackground);
''',
      'rain_ntp_background')

# Manifest: the picker and crop screen.
patch('chrome/android/java/AndroidManifest.xml',
      '    </application>\n',
      '''        <activity android:name="org.chromium.chrome.browser.feed.RainNtpBackgroundActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:theme="@android:style/Theme.DeviceDefault.NoActionBar"
            android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|navigation|density|uiMode">
        </activity>
    </application>
''',
      'RainNtpBackgroundActivity')
