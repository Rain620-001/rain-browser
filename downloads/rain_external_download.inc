// Rain Browser: hands downloads to an external download manager app.
// Copied to chrome/browser/download/ by patch.sh and included from
// chrome_download_manager_delegate.cc (Android only). The Java side is
// RainExternalDownload.java.

#include <string>

#include "base/android/jni_android.h"
#include "base/android/jni_string.h"
#include "base/functional/bind.h"
#include "base/strings/string_util.h"
#include "chrome/browser/download/android/jni_headers/RainExternalDownload_jni.h"  // nogncheck
#include "content/public/browser/browser_context.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/web_contents.h"
#include "net/cookies/canonical_cookie.h"
#include "net/cookies/cookie_options.h"
#include "net/cookies/cookie_partition_key_collection.h"
#include "net/http/http_content_disposition.h"
#include "services/network/public/mojom/cookie_manager.mojom.h"
#include "url/gurl.h"

namespace {

void RainLaunchExternalDownload(const GURL& url,
                                const std::string& user_agent,
                                const std::string& referrer,
                                const std::string& mime_type,
                                const std::string& file_name,
                                const std::string& cookies) {
  JNIEnv* env = base::android::AttachCurrentThread();
  Java_RainExternalDownload_launch(env, url.spec(), user_agent, referrer,
                                   mime_type, file_name, cookies);
}

void RainOnCookiesForExternalDownload(
    GURL url,
    std::string user_agent,
    std::string referrer,
    std::string mime_type,
    std::string file_name,
    const net::CookieAccessResultList& cookies,
    const net::CookieAccessResultList& excluded_cookies) {
  RainLaunchExternalDownload(url, user_agent, referrer, mime_type, file_name,
                             net::CanonicalCookie::BuildCookieLine(cookies));
}

// Returns true when the download was handed to another app, so the browser
// must not download it itself.
bool RainMaybeHandOffDownload(content::WebContents* web_contents,
                              const GURL& url,
                              const std::string& user_agent,
                              const std::string& content_disposition,
                              const std::string& mime_type,
                              bool is_transient) {
  // Background downloads, blob:/data: URLs and extension packages stay in the
  // browser. Incognito downloads are never shared with other apps.
  if (is_transient || !web_contents || !url.SchemeIsHTTPOrHTTPS() ||
      mime_type == "application/x-chrome-extension" ||
      base::EndsWith(url.path(), ".crx",
                     base::CompareCase::INSENSITIVE_ASCII)) {
    return false;
  }
  content::BrowserContext* context = web_contents->GetBrowserContext();
  if (!context || context->IsOffTheRecord()) {
    return false;
  }
  JNIEnv* env = base::android::AttachCurrentThread();
  if (!Java_RainExternalDownload_isEnabled(env)) {
    return false;
  }

  const GURL& page = web_contents->GetLastCommittedURL();
  // Download navigations don't commit, so this is the page that started it.
  std::string referrer =
      page.SchemeIsHTTPOrHTTPS() ? page.spec() : std::string();
  std::string file_name =
      net::HttpContentDisposition(content_disposition, std::string())
          .filename();

  if (!Java_RainExternalDownload_shouldShareCookies(env)) {
    RainLaunchExternalDownload(url, user_agent, referrer, mime_type, file_name,
                               std::string());
    return true;
  }

  // The tab's own storage: each workspace has its own cookies.
  web_contents->GetPrimaryMainFrame()
      ->GetStoragePartition()
      ->GetCookieManagerForBrowserProcess()
      ->GetCookieList(url, net::CookieOptions::MakeAllInclusive(),
                      net::CookiePartitionKeyCollection(),
                      base::BindOnce(&RainOnCookiesForExternalDownload, url,
                                     user_agent, referrer, mime_type,
                                     file_name));
  return true;
}

}  // namespace
