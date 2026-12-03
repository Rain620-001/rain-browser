// Rain Browser: hands downloads to an external download manager app.
// Copied into chrome/browser/download/android/java/src/org/chromium/chrome/browser/download/
// by patch.sh. Called from native code in rain_external_download.inc.

package org.chromium.chrome.browser.download;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Browser;
import android.text.TextUtils;

import androidx.preference.ListPreference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;
import androidx.preference.SwitchPreferenceCompat;

import org.jni_zero.CalledByNative;
import org.jni_zero.JniType;

import org.chromium.base.ApplicationStatus;
import org.chromium.base.ContextUtils;
import org.chromium.base.Log;
import org.chromium.base.PackageManagerUtils;
import org.chromium.ui.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sends downloads to a download manager app picked in Settings > Downloads. */
public final class RainExternalDownload {
    private static final String TAG = "RainExtDownload";

    /** Package name of the chosen app, VALUE_ASK, or empty for off. */
    static final String PREF_TARGET = "rain_external_download_target";

    /** Whether cookies for the download URL are passed to the app. */
    static final String PREF_SHARE_COOKIES = "rain_external_download_cookies";

    static final String VALUE_OFF = "";
    static final String VALUE_ASK = "ask";

    private static final String SAMPLE_URL = "https://example.com/file.zip";

    private RainExternalDownload() {}

    private static SharedPreferences prefs() {
        return ContextUtils.getAppSharedPreferences();
    }

    private static String getTarget() {
        String value = prefs().getString(PREF_TARGET, VALUE_OFF);
        return value == null ? VALUE_OFF : value;
    }

    /** True when downloads should go to another app instead of being saved by the browser. */
    @CalledByNative
    static boolean isEnabled() {
        String target = getTarget();
        if (target.isEmpty()) return false;
        if (VALUE_ASK.equals(target)) return true;
        // If the chosen app was uninstalled, fall back to downloading in the browser.
        return findActivity(viewIntent(Uri.parse(SAMPLE_URL)), target) != null
                || findActivity(sendIntent(SAMPLE_URL), target) != null;
    }

    @CalledByNative
    static boolean shouldShareCookies() {
        return prefs().getBoolean(PREF_SHARE_COOKIES, true);
    }

    @CalledByNative
    static void launch(
            @JniType("std::string") String url,
            @JniType("std::string") String userAgent,
            @JniType("std::string") String referrer,
            @JniType("std::string") String mimeType,
            @JniType("std::string") String fileName,
            @JniType("std::string") String cookies) {
        Activity activity = ApplicationStatus.getLastTrackedFocusedActivity();
        Context context = activity != null ? activity : ContextUtils.getApplicationContext();
        String target = getTarget();

        Intent intent;
        if (VALUE_ASK.equals(target)) {
            Intent view = viewIntent(Uri.parse(url));
            addExtras(view, userAgent, referrer, mimeType, fileName, cookies);
            intent = Intent.createChooser(view, "Download with");
            intent.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ownComponents(view));
        } else {
            intent = viewIntent(Uri.parse(url));
            ActivityInfo info = findActivity(intent, target);
            if (info == null) {
                intent = sendIntent(url);
                info = findActivity(intent, target);
            }
            if (info == null) {
                showError(context, "Download manager app not found. Download cancelled.");
                return;
            }
            intent.setComponent(new ComponentName(info.packageName, info.name));
            addExtras(intent, userAgent, referrer, mimeType, fileName, cookies);
        }
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        try {
            context.startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not start download manager", e);
            showError(context, "Couldn't open the download manager. Download cancelled.");
        }
    }

    private static Intent viewIntent(Uri uri) {
        return new Intent(Intent.ACTION_VIEW, uri);
    }

    private static Intent sendIntent(String url) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, url);
        return intent;
    }

    /** Passes request details under the extra names that common download managers read. */
    private static void addExtras(
            Intent intent,
            String userAgent,
            String referrer,
            String mimeType,
            String fileName,
            String cookies) {
        Bundle headers = new Bundle();
        if (!TextUtils.isEmpty(userAgent)) {
            headers.putString("User-Agent", userAgent);
            intent.putExtra("extra_useragent", userAgent);
        }
        if (!TextUtils.isEmpty(referrer)) {
            headers.putString("Referer", referrer);
            intent.putExtra("extra_referer", referrer);
        }
        if (!TextUtils.isEmpty(cookies)) {
            headers.putString("Cookie", cookies);
            intent.putExtra("extra_cookies", cookies);
        }
        if (!headers.isEmpty()) intent.putExtra(Browser.EXTRA_HEADERS, headers);
        if (!TextUtils.isEmpty(fileName)) {
            intent.putExtra("extra_filename", fileName);
            intent.putExtra(Intent.EXTRA_TITLE, fileName);
        }
        if (!TextUtils.isEmpty(mimeType)) intent.putExtra("extra_mimetype", mimeType);
    }

    private static ActivityInfo findActivity(Intent intent, String packageName) {
        Intent query = new Intent(intent);
        query.setPackage(packageName);
        for (ResolveInfo info : PackageManagerUtils.queryIntentActivities(query, 0)) {
            if (info.activityInfo != null && info.activityInfo.exported) return info.activityInfo;
        }
        return null;
    }

    private static ComponentName[] ownComponents(Intent intent) {
        String self = ContextUtils.getApplicationContext().getPackageName();
        List<ComponentName> own = new ArrayList<>();
        for (ResolveInfo info : PackageManagerUtils.queryIntentActivities(intent, 0)) {
            if (info.activityInfo != null && self.equals(info.activityInfo.packageName)) {
                own.add(new ComponentName(info.activityInfo.packageName, info.activityInfo.name));
            }
        }
        return own.toArray(new ComponentName[0]);
    }

    /** Apps that can open a download link, then apps that only accept shared text. */
    private static Map<String, String> candidateApps(Context context) {
        PackageManager pm = context.getPackageManager();
        String self = context.getPackageName();
        Map<String, String> apps = new LinkedHashMap<>();
        Map<String, String> shareOnly = new LinkedHashMap<>();
        for (ResolveInfo info :
                PackageManagerUtils.queryIntentActivities(viewIntent(Uri.parse(SAMPLE_URL)), 0)) {
            String pkg = info.activityInfo.packageName;
            if (!self.equals(pkg) && !apps.containsKey(pkg)) {
                apps.put(pkg, String.valueOf(info.activityInfo.applicationInfo.loadLabel(pm)));
            }
        }
        for (ResolveInfo info : PackageManagerUtils.queryIntentActivities(sendIntent(SAMPLE_URL), 0)) {
            String pkg = info.activityInfo.packageName;
            if (!self.equals(pkg) && !apps.containsKey(pkg) && !shareOnly.containsKey(pkg)) {
                shareOnly.put(
                        pkg,
                        info.activityInfo.applicationInfo.loadLabel(pm) + " (share link)");
            }
        }
        apps.putAll(shareOnly);
        return apps;
    }

    private static void showError(Context context, String message) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }

    /** Adds the external download manager settings to Settings > Downloads. */
    public static void addPreferences(PreferenceFragmentCompat fragment) {
        Context context = fragment.getPreferenceManager().getContext();
        PreferenceScreen screen = fragment.getPreferenceScreen();

        Map<String, String> apps = candidateApps(context);
        List<CharSequence> entries = new ArrayList<>();
        List<CharSequence> values = new ArrayList<>();
        entries.add("Off (download in Rain Browser)");
        values.add(VALUE_OFF);
        entries.add("Ask every time");
        values.add(VALUE_ASK);
        for (Map.Entry<String, String> app : apps.entrySet()) {
            entries.add(app.getValue());
            values.add(app.getKey());
        }

        String current = getTarget();
        if (!values.contains(current)) current = VALUE_OFF;

        ListPreference target = new ListPreference(context);
        target.setKey(PREF_TARGET);
        target.setPersistent(false);
        target.setIconSpaceReserved(false);
        target.setTitle("External download manager");
        target.setDialogTitle("Send downloads to");
        target.setEntries(entries.toArray(new CharSequence[0]));
        target.setEntryValues(values.toArray(new CharSequence[0]));
        target.setValue(current);
        target.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());

        SwitchPreferenceCompat cookies = new SwitchPreferenceCompat(context);
        cookies.setKey(PREF_SHARE_COOKIES);
        cookies.setPersistent(false);
        cookies.setIconSpaceReserved(false);
        cookies.setTitle("Send cookies to download manager");
        cookies.setSummary(
                "Needed for downloads from sites you are signed in to. The app can read"
                        + " these cookies.");
        cookies.setChecked(shouldShareCookies());
        cookies.setVisible(!current.isEmpty());

        target.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    String value = String.valueOf(newValue);
                    prefs().edit().putString(PREF_TARGET, value).apply();
                    cookies.setVisible(!value.isEmpty());
                    return true;
                });
        cookies.setOnPreferenceChangeListener(
                (preference, newValue) -> {
                    prefs().edit().putBoolean(PREF_SHARE_COOKIES, (Boolean) newValue).apply();
                    return true;
                });

        screen.addPreference(target);
        screen.addPreference(cookies);
    }
}
