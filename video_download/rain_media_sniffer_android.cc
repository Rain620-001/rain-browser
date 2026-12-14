// Rain Browser: remembers the video and audio requests each tab makes.
//
// Many sites stream a video in pieces (HLS or DASH playlists, or one file
// fetched in ranges), so the <video> element's address is a blob: URL that
// can't be downloaded. Every WebContents gets a RainMediaSniffer (attached in
// universal_web_contents_observers.cc), which keeps the playlists and media
// files the page loaded. "Download video" in the long-press menu reads them
// through RainMediaSniffer.java and downloads the stream itself
// (RainVideoDownloader.java). video_download.sh copies this file to
// chrome/browser/android/.

#include <stdint.h>

#include <deque>
#include <initializer_list>
#include <string>

#include "base/android/jni_string.h"
#include "base/strings/string_number_conversions.h"
#include "base/strings/string_util.h"
#include "content/public/browser/global_request_id.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/web_contents.h"
#include "content/public/browser/web_contents_observer.h"
#include "content/public/browser/web_contents_user_data.h"
#include "third_party/blink/public/mojom/loader/resource_load_info.mojom.h"
#include "url/gurl.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "chrome/android/chrome_jni_headers/RainMediaSniffer_jni.h"

namespace rain {

namespace {

constexpr size_t kMaxManifests = 40;
constexpr size_t kMaxMediaFiles = 300;

bool EndsWithAny(const std::string& path,
                 std::initializer_list<const char*> suffixes) {
  for (const char* suffix : suffixes) {
    if (base::EndsWith(path, suffix, base::CompareCase::SENSITIVE)) {
      return true;
    }
  }
  return false;
}

// "hls", "dash", "media" or "" for requests that aren't video or audio.
std::string Classify(const GURL& url, const std::string& raw_mime) {
  const std::string mime = base::ToLowerASCII(raw_mime);
  const std::string path = base::ToLowerASCII(url.path());
  if (mime.find("mpegurl") != std::string::npos ||
      EndsWithAny(path, {".m3u8", ".m3u"})) {
    return "hls";
  }
  if (mime == "application/dash+xml" || EndsWithAny(path, {".mpd"})) {
    return "dash";
  }
  if (base::StartsWith(mime, "video/") || base::StartsWith(mime, "audio/") ||
      EndsWithAny(path, {".mp4", ".m4v", ".webm", ".mov", ".mkv", ".m4a",
                         ".mp3", ".ogg", ".oga", ".ogv", ".aac", ".ts",
                         ".m4s", ".flv", ".3gp"})) {
    return "media";
  }
  return std::string();
}

// Tabs and newlines separate fields and entries for the Java side.
std::string Clean(const std::string& value) {
  std::string out = value;
  for (char& c : out) {
    if (c == '\t' || c == '\r' || c == '\n') {
      c = ' ';
    }
  }
  return out;
}

}  // namespace

class RainMediaSniffer : public content::WebContentsObserver,
                         public content::WebContentsUserData<RainMediaSniffer> {
 public:
  RainMediaSniffer(const RainMediaSniffer&) = delete;
  RainMediaSniffer& operator=(const RainMediaSniffer&) = delete;
  ~RainMediaSniffer() override = default;

  // One line per request, oldest first: kind, mime type, bytes received,
  // address of the frame that made it, request address.
  std::string Dump() const {
    std::string out;
    for (const auto* list : {&manifests_, &media_}) {
      for (const Entry& entry : *list) {
        out += entry.kind + "\t" + Clean(entry.mime) + "\t" +
               base::NumberToString(entry.bytes) + "\t" +
               Clean(entry.frame_url) + "\t" + Clean(entry.url) + "\n";
      }
    }
    return out;
  }

  // content::WebContentsObserver:
  void ResourceLoadComplete(
      content::RenderFrameHost* render_frame_host,
      const content::GlobalRequestID& request_id,
      const GURL& original_url,
      const blink::mojom::ResourceLoadInfo& info) override {
    GURL url = info.final_url.is_valid() ? info.final_url : original_url;
    if (!url.is_valid() || !url.SchemeIsHTTPOrHTTPS()) {
      return;
    }
    if (info.http_status_code >= 400) {
      return;
    }
    std::string kind = Classify(url, info.mime_type);
    if (kind.empty()) {
      return;
    }
    std::string frame_url;
    if (render_frame_host) {
      frame_url = render_frame_host->GetLastCommittedURL().spec();
    }
    std::deque<Entry>& list = kind == "media" ? media_ : manifests_;
    const size_t max = kind == "media" ? kMaxMediaFiles : kMaxManifests;
    int64_t bytes = static_cast<int64_t>(info.raw_body_bytes.InBytes());
    for (auto it = list.begin(); it != list.end(); ++it) {
      if (it->url == url.spec()) {
        bytes += it->bytes;
        list.erase(it);
        break;
      }
    }
    list.push_back(Entry{kind, info.mime_type, bytes, frame_url, url.spec()});
    while (list.size() > max) {
      list.pop_front();
    }
  }

  void PrimaryPageChanged(content::Page& page) override {
    manifests_.clear();
    media_.clear();
  }

 private:
  friend class content::WebContentsUserData<RainMediaSniffer>;

  struct Entry {
    std::string kind;
    std::string mime;
    int64_t bytes;
    std::string frame_url;
    std::string url;
  };

  explicit RainMediaSniffer(content::WebContents* web_contents)
      : content::WebContentsObserver(web_contents),
        content::WebContentsUserData<RainMediaSniffer>(*web_contents) {}

  std::deque<Entry> manifests_;
  std::deque<Entry> media_;

  WEB_CONTENTS_USER_DATA_KEY_DECL();
};

WEB_CONTENTS_USER_DATA_KEY_IMPL(RainMediaSniffer);

}  // namespace rain

// Called for every WebContents (universal_web_contents_observers.cc).
void RainAttachMediaSniffer(content::WebContents* web_contents) {
  rain::RainMediaSniffer::CreateForWebContents(web_contents);
}

static std::string JNI_RainMediaSniffer_GetRequests(
    JNIEnv* env,
    const base::android::JavaRef<jobject>& jweb_contents) {
  content::WebContents* web_contents =
      content::WebContents::FromJavaWebContents(jweb_contents);
  if (!web_contents) {
    return std::string();
  }
  rain::RainMediaSniffer* sniffer =
      rain::RainMediaSniffer::FromWebContents(web_contents);
  return sniffer ? sniffer->Dump() : std::string();
}

DEFINE_JNI(RainMediaSniffer)
