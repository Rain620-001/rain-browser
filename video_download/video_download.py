#!/usr/bin/env python3
# Rain Browser: "Download video" in the long-press menu of every video.
#
# - Blink: a long-press on a player's overlay (its controls, captions or a
#   transparent layer) finds the <video> underneath, so the video menu shows.
# - Every tab remembers the playlists and media files it loads
#   (rain_media_sniffer_android.cc).
# - "Download video" is offered for every video. A video that plays one file is
#   downloaded normally. A streamed one (blob:, HLS, DASH, ranged files) goes to
#   RainVideoDownloader.java, which downloads and merges the stream itself.
# Run from chromium/src by video_download.sh.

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


# --- Build files ------------------------------------------------------------------

patch('chrome/android/chrome_java_sources.gni',
      '  "java/src/org/chromium/chrome/browser/contextmenu/ChromeContextMenuPopulator.java",\n',
      '  "java/src/org/chromium/chrome/browser/contextmenu/ChromeContextMenuPopulator.java",\n'
      '  "java/src/org/chromium/chrome/browser/contextmenu/RainMediaSniffer.java",\n'
      '  "java/src/org/chromium/chrome/browser/contextmenu/RainVideoDownloader.java",\n',
      'contextmenu/RainVideoDownloader.java')

patch('chrome/android/BUILD.gn',
      '      "java/src/org/chromium/chrome/browser/tab/tab_restore/HistoricalTabSaverImpl.java",\n',
      '      "java/src/org/chromium/chrome/browser/tab/tab_restore/HistoricalTabSaverImpl.java",\n'
      '      "java/src/org/chromium/chrome/browser/contextmenu/RainMediaSniffer.java",\n',
      'contextmenu/RainMediaSniffer.java')

patch('chrome/browser/android/BUILD.gn',
      '      "historical_tab_saver.cc",\n',
      '      "historical_tab_saver.cc",\n'
      '      "rain_media_sniffer_android.cc",\n',
      '"rain_media_sniffer_android.cc"')

# --- Attach the sniffer to every WebContents ----------------------------------------

UNIVERSAL = 'chrome/browser/universal_web_contents_observers.cc'
patch(UNIVERSAL,
      '#include "extensions/buildflags/buildflags.h"\n',
      '#include "extensions/buildflags/buildflags.h"\n'
      '#include "build/build_config.h"\n'
      '\n'
      '#if BUILDFLAG(IS_ANDROID)\n'
      '// Rain: remembers the video and audio requests of a page\n'
      '// (chrome/browser/android/rain_media_sniffer_android.cc).\n'
      'void RainAttachMediaSniffer(content::WebContents* web_contents);\n'
      '#endif\n',
      'void RainAttachMediaSniffer(content::WebContents* web_contents);')

patch(UNIVERSAL,
      '''  if (auto* pm_registry =
          performance_manager::PerformanceManagerRegistry::GetInstance()) {
''',
      '''#if BUILDFLAG(IS_ANDROID)
  RainAttachMediaSniffer(web_contents);
#endif

  if (auto* pm_registry =
          performance_manager::PerformanceManagerRegistry::GetInstance()) {
''',
      '  RainAttachMediaSniffer(web_contents);\n')

# --- Blink: find the video under a player's overlay -----------------------------

CMC = 'third_party/blink/renderer/core/page/context_menu_controller.cc'
patch(CMC,
      'Node* ContextMenuController::GetContextMenuNodeWithImageContents() {\n',
      '''// Rain: the <video> under a long-press when a player covers it with its own
// controls, captions or a transparent layer. Stops at an opaque layer.
static HTMLVideoElement* RainVideoUnderTouch(const HitTestResult& hit_result) {
  Node* inner = hit_result.InnerNode();
  if (!inner) {
    return nullptr;
  }
  LocalFrame* frame = inner->GetDocument().GetFrame();
  for (const auto& raw_node : hit_result.ListBasedTestResult()) {
    Node* node = raw_node.Get();
    if (!node || node->GetDocument().GetFrame() != frame) {
      continue;
    }
    Node* host = node;
    if (node->IsInUserAgentShadowRoot() && node->OwnerShadowHost()) {
      host = node->OwnerShadowHost();
    }
    if (auto* video = DynamicTo<HTMLVideoElement>(host)) {
      if (video->GetLayoutObject() && video->GetLayoutObject()->IsMedia()) {
        return video;
      }
    }
    if (node->GetLayoutBox() &&
        node->GetLayoutBox()->BackgroundIsKnownToBeOpaqueInRect(
            HitTestLocation::RectForPoint(hit_result.PointInInnerNodeFrame()))) {
      return nullptr;
    }
  }
  return nullptr;
}

Node* ContextMenuController::GetContextMenuNodeWithImageContents() {
''',
      'RainVideoUnderTouch(const HitTestResult& hit_result)')

patch(CMC,
      '''  if (!result.AbsoluteMediaURL().IsEmpty() ||
      result.GetMediaStreamDescriptor() || result.GetMediaSourceHandle()) {
    if (!result.AbsoluteMediaURL().IsEmpty())
      data.src_url = GURL(result.AbsoluteMediaURL());

    // We know that if absoluteMediaURL() is not empty or element has a media
    // stream descriptor or element has a media source handle, then this is a
    // media element.
    auto* media_element = To<HTMLMediaElement>(result.InnerNode());
''',
      '''  // Rain: a long-press on a player's overlay shows the menu of the video under
  // it (with "Download video").
  HTMLVideoElement* rain_video = nullptr;
  if (from_touch && result.AbsoluteMediaURL().IsEmpty() &&
      !result.GetMediaStreamDescriptor() && !result.GetMediaSourceHandle()) {
    rain_video = RainVideoUnderTouch(hit_test_result_);
    if (rain_video && rain_video->currentSrc().IsEmpty()) {
      rain_video = nullptr;
    }
  }

  if (rain_video || !result.AbsoluteMediaURL().IsEmpty() ||
      result.GetMediaStreamDescriptor() || result.GetMediaSourceHandle()) {
    if (rain_video) {
      data.src_url = GURL(rain_video->currentSrc());
    } else if (!result.AbsoluteMediaURL().IsEmpty()) {
      data.src_url = GURL(result.AbsoluteMediaURL());
    }

    // We know that if absoluteMediaURL() is not empty or element has a media
    // stream descriptor or element has a media source handle, then this is a
    // media element.
    HTMLMediaElement* media_element =
        rain_video ? static_cast<HTMLMediaElement*>(rain_video)
                   : To<HTMLMediaElement>(result.InnerNode());
''',
      'HTMLVideoElement* rain_video = nullptr;')

# --- Long-press menu --------------------------------------------------------------

POPULATOR = ('chrome/android/java/src/org/chromium/chrome/browser/contextmenu/'
             'ChromeContextMenuPopulator.java')

# Offer "Download video" for every video, streamed ones too.
patch(POPULATOR,
      '''            if (mParams.canSaveMedia()
                    && UrlUtilities.isDownloadableScheme(mParams.getSrcUrl())
                    && mMode != ContextMenuMode.THIN_WEB_VIEW) {
                videoGroup.add(''',
      '''            // Rain: every video can be downloaded (RainVideoDownloader handles streams).
            if (mMode != ContextMenuMode.THIN_WEB_VIEW) {
                videoGroup.add(''',
      '// Rain: every video can be downloaded')

patch(POPULATOR,
      '''            } else if (mItemDelegate.startDownload(mParams.getSrcUrl(), /* isLink= */ false)) {
                mNativeDelegate.startDownload(mParams.getSrcUrl(), /* isMedia= */ true);
''',
      '''            } else if (RainVideoDownloader.shouldHandle(mParams)) {
                RainVideoDownloader.start(mContext, mItemDelegate.getWebContents(), mParams);
            } else if (mItemDelegate.startDownload(mParams.getSrcUrl(), /* isLink= */ false)) {
                mNativeDelegate.startDownload(mParams.getSrcUrl(), /* isMedia= */ true);
''',
      'RainVideoDownloader.start(mContext')

# --- App menu: "Download video" for players that replace the long-press menu ----------

patch('chrome/android/java/res/values/ids.xml',
      '</resources>\n',
      '    <item type="id" name="rain_download_video_menu_id" />\n</resources>\n',
      'name="rain_download_video_menu_id"')

RVD = 'org.chromium.chrome.browser.contextmenu.RainVideoDownloader'
MENU = ('chrome/android/java/src/org/chromium/chrome/browser/tabbed_mode/'
        'TabbedAppMenuPropertiesDelegate.java')
with open(MENU, encoding='utf-8') as f:
    menu = f.read()
if 'R.id.rain_download_video_menu_id,' in menu:
    print(f'already patched: {MENU}')
else:
    find_item = ('        if (shouldShowFindInPageItem(currentTab)) '
                 'modelList.add(buildFindInPageItem(currentTab));\n')
    if menu.count(find_item) < 1:
        sys.exit(f'{MENU}: Find in page item not found')
    menu = menu.replace(find_item, find_item + f'''
        // Rain: Download video, when the page has loaded one.
        if (currentTab != null
                && !currentTab.isNativePage()
                && {RVD}.pageHasVideo(currentTab.getWebContents())) {{
            modelList.add(
                    {RVD}.labelMenuItem(
                            new ListItem(
                                    AppMenuHandler.AppMenuItemType.STANDARD,
                                    AppMenuItemUtils.buildModelForStandardMenuItem(
                                            mContext,
                                            getAppMenuItemTheme(),
                                            R.id.rain_download_video_menu_id,
                                            R.string.menu_find_in_page,
                                            shouldShowIconBeforeItem()
                                                    ? R.drawable.ic_file_download_24dp
                                                    : Resources.ID_NULL,
                                            isMenuIconAtStart())),
                            mContext));
        }}
''')
    with open(MENU, 'w', encoding='utf-8') as f:
        f.write(menu)
    print(f'patched: {MENU}')

patch('chrome/android/java/src/org/chromium/chrome/browser/ChromeTabbedActivity.java',
      '        boolean currentTabIsNtp = isTabNtp(currentTab);\n',
      f'''        boolean currentTabIsNtp = isTabNtp(currentTab);
        // Rain: Download video.
        if (id == R.id.rain_download_video_menu_id) {{
            if (currentTab != null) {{
                {RVD}.startForPage(this, currentTab.getWebContents());
            }}
            return true;
        }}
''',
      f'{RVD}.startForPage(this')
