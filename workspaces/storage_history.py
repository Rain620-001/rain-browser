#!/usr/bin/env python3
# Workspaces, stages 2 and 3: each workspace keeps its own cookies, site storage
# and history. Run from chromium/src (workspaces.sh runs it).
#
# Storage: the tabs of a workspace are created in a fixed storage partition
# ("rain-workspace", <storage key>). Content keeps a fixed partition across
# navigations, popups and prerendering, so everything the tab loads stays in
# that workspace's cookie jar, cache and site storage. The storage key of each
# workspace is managed by RainWorkspaces.java ("" = the default storage).
#
# History: visits made in a workspace's partition are tagged with
# "rain-ws:<storage key>" in the visit's app_id, and the history page of a
# workspace only shows that workspace's visits.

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


SITE_INSTANCE_INCLUDES = '''#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/site_instance.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/storage_partition_config.h"
#include "url/gurl.h"
'''

# A new tab opened by the browser itself (reopen closed tab, chrome.tabs.create)
# stays in the storage of the tab it was opened from.
INHERIT_HELPER = '''namespace {
// Rain: a tab opened from a workspace uses that workspace's own storage, which
// is the storage of the tab it was opened from.
scoped_refptr<content::SiteInstance> RainWorkspaceSiteInstance(
    Profile* profile,
    content::WebContents* from) {
  if (!profile || !from || from->GetBrowserContext() != profile) {
    return nullptr;
  }
  const content::StoragePartitionConfig& config =
      from->GetPrimaryMainFrame()->GetStoragePartition()->GetConfig();
  if (config.is_default()) {
    return nullptr;
  }
  return content::SiteInstance::CreateForFixedStoragePartition(profile, GURL(),
                                                               config);
}
}  // namespace

'''

# ---------------------------------------------------------------- storage: Java

F = 'chrome/browser/android/content/java/src/org/chromium/chrome/browser/content/WebContentsFactory.java'
patch(F, '''            boolean usesPlatformAutofill,
            long targetNetwork) {
        if (sWebContentsForTesting != null) {
            return sWebContentsForTesting;
        }
        return WebContentsFactoryJni.get()
                .createWebContents(
                        profile,
                        initiallyHidden,
                        initializeRenderer,
                        usesPlatformAutofill,
                        targetNetwork,
                        maybeCreateWebContentsCreationException(profile));
    }
''', '''            boolean usesPlatformAutofill,
            long targetNetwork) {
        return createWebContents(
                profile,
                initiallyHidden,
                initializeRenderer,
                usesPlatformAutofill,
                targetNetwork,
                /* storageKey= */ "");
    }

    /**
     * Rain: builds a {@link WebContents} in the storage of a workspace.
     *
     * @param storageKey The workspace's storage key, or "" for the default storage.
     */
    public static WebContents createWebContents(
            Profile profile,
            boolean initiallyHidden,
            boolean initializeRenderer,
            String storageKey) {
        return createWebContents(
                profile,
                initiallyHidden,
                initializeRenderer,
                /* usesPlatformAutofill= */ false,
                /* targetNetwork= */ NetId.INVALID,
                storageKey);
    }

    private static WebContents createWebContents(
            Profile profile,
            boolean initiallyHidden,
            boolean initializeRenderer,
            boolean usesPlatformAutofill,
            long targetNetwork,
            String storageKey) {
        if (sWebContentsForTesting != null) {
            return sWebContentsForTesting;
        }
        return WebContentsFactoryJni.get()
                .createWebContents(
                        profile,
                        initiallyHidden,
                        initializeRenderer,
                        usesPlatformAutofill,
                        targetNetwork,
                        storageKey,
                        maybeCreateWebContentsCreationException(profile));
    }
''')
patch(F, '''                long targetNetwork,
                @Nullable Throwable javaCreator);''', '''                long targetNetwork,
                @JniType("std::string") String storageKey,
                @Nullable Throwable javaCreator);''')

F = 'chrome/browser/tab/java/src/org/chromium/chrome/browser/tab/WebContentsState.java'
patch(F, '''            Profile profile, boolean isHidden, boolean noRenderer) {
        return WebContentsStateJni.get()
                .restoreContentsFromByteBuffer(profile, buffer(), version(), isHidden, noRenderer);
    }''', '''            Profile profile, boolean isHidden, boolean noRenderer) {
        return restoreWebContents(profile, isHidden, noRenderer, /* storageKey= */ "");
    }

    /**
     * Rain: creates a {@link WebContents} from the buffer in the storage of a workspace.
     *
     * @param storageKey The workspace's storage key, or "" for the default storage.
     */
    public @Nullable WebContents restoreWebContents(
            Profile profile, boolean isHidden, boolean noRenderer, String storageKey) {
        return WebContentsStateJni.get()
                .restoreContentsFromByteBuffer(
                        profile, buffer(), version(), isHidden, noRenderer, storageKey);
    }''')
patch(F, '''                int savedStateVersion,
                boolean initiallyHidden,
                boolean noRenderer);''', '''                int savedStateVersion,
                boolean initiallyHidden,
                boolean noRenderer,
                @JniType("std::string") String storageKey);''')

F = 'chrome/android/java/src/org/chromium/chrome/browser/tab/TabImpl.java'
patch(F, 'WebContentsFactory.createWebContents(',
      'org.chromium.chrome.browser.multiwindow.RainWorkspaces.createWebContents(this, ',
      count=4)
patch(F, 'mWebContentsState.restoreWebContents(getProfile(), isHidden(), noRenderer);',
      'mWebContentsState.restoreWebContents(getProfile(), isHidden(), noRenderer,\n'
      '                            org.chromium.chrome.browser.multiwindow.RainWorkspaces\n'
      '                                    .getStorageKey(this));')

# The spare tab is made ahead of time in the default storage, so only the
# workspace that uses the default storage may take it.
F = 'chrome/android/java/src/org/chromium/chrome/browser/tabmodel/ChromeTabCreator.java'
patch(F, '''            } else if (WarmupManager.getInstance()
                    .hasSpareTab(getProfile(), /* targetsNetwork= */ false)) {''', '''            } else if (org.chromium.chrome.browser.multiwindow.RainWorkspaces
                            .usesDefaultStorage(mNativeWindow)
                    && WarmupManager.getInstance()
                            .hasSpareTab(getProfile(), /* targetsNetwork= */ false)) {''')

F = 'chrome/android/java/src/org/chromium/chrome/browser/multiwindow/ChromeMultiInstancePersistentStore.java'
patch(F, '''    static void deleteInstanceState(int instanceId) {
        assert sData != null;''', '''    static void deleteInstanceState(int instanceId) {
        RainWorkspaces.onWorkspaceDeleted(instanceId);
        assert sData != null;''')

# -------------------------------------------------------------- storage: native

F = 'chrome/browser/android/content/web_contents_factory.cc'
patch(F, '''#include "content/public/browser/web_contents.h"
''', '''#include "content/public/browser/web_contents.h"
#include "url/gurl.h"
''')
patch(F, '''#include "content/public/browser/web_contents.h"
#include "url/gurl.h"
''', '''#include "base/android/jni_string.h"
#include "content/public/browser/web_contents.h"
#include "url/gurl.h"
''')
patch(F, '''static ScopedJavaLocalRef<jobject> JNI_WebContentsFactory_CreateWebContents(
''', '''// Rain: the tabs of a workspace use that workspace's own cookies and site
// storage. An empty key means the browser's default storage.
static scoped_refptr<content::SiteInstance> RainWorkspaceSiteInstance(
    Profile* profile,
    const std::string& storage_key) {
  if (storage_key.empty() || profile->IsOffTheRecord()) {
    return nullptr;
  }
  return content::SiteInstance::CreateForFixedStoragePartition(
      profile, GURL(),
      content::StoragePartitionConfig::Create(profile, "rain-workspace",
                                              storage_key,
                                              /*in_memory=*/false));
}

static ScopedJavaLocalRef<jobject> JNI_WebContentsFactory_CreateWebContents(
''')
patch(F, '''    int64_t j_target_network,
    const JavaRef<jthrowable>& j_creator_location) {
  content::WebContents::CreateParams params(profile);''', '''    int64_t j_target_network,
    const std::string& storage_key,
    const JavaRef<jthrowable>& j_creator_location) {
  content::WebContents::CreateParams params(
      profile, RainWorkspaceSiteInstance(profile, storage_key));''')

F = 'chrome/browser/tab/web_contents_state.h'
patch(F, '''class BrowserContext;
class WebContents;
}  // namespace content''', '''class BrowserContext;
class SiteInstance;
class WebContents;
}  // namespace content''')
patch(F, '''      bool initially_hidden,
      bool no_renderer);

  // Restores a WebContents from the passed in WebContentsStateByteBuffer.''', '''      bool initially_hidden,
      bool no_renderer,
      // Rain: the workspace storage to restore into. Null means default.
      content::SiteInstance* site_instance = nullptr);

  // Restores a WebContents from the passed in WebContentsStateByteBuffer.''')

F = 'chrome/browser/tab/web_contents_state.cc'
patch(F, '''#include "chrome/browser/tab/web_contents_state.h"
''', '''#include "chrome/browser/tab/web_contents_state.h"

#include "content/public/browser/site_instance.h"
#include "content/public/browser/storage_partition_config.h"
#include "url/gurl.h"
''')
patch(F, '''    bool initially_hidden,
    bool no_renderer) {
  bool is_off_the_record = browser_context->IsOffTheRecord();''', '''    bool initially_hidden,
    bool no_renderer,
    content::SiteInstance* site_instance) {
  bool is_off_the_record = browser_context->IsOffTheRecord();''')
patch(F, '''  WebContents::CreateParams params(browser_context);''',
      '''  WebContents::CreateParams params(browser_context,
                                   base::WrapRefCounted(site_instance));''')
patch(F, '''    bool initially_hidden,
    bool no_renderer) {
  base::span<const uint8_t> span =
      base::android::JavaByteBufferToSpan(env, state);

  return WebContentsState::RestoreContentsFromByteBuffer(
             profile, span, saved_state_version, initially_hidden, no_renderer)
      .release();''', '''    bool initially_hidden,
    bool no_renderer,
    const std::string& storage_key) {
  base::span<const uint8_t> span =
      base::android::JavaByteBufferToSpan(env, state);

  // Rain: restore the tab into its workspace's own storage.
  scoped_refptr<content::SiteInstance> site_instance;
  if (!storage_key.empty() && !profile->IsOffTheRecord()) {
    site_instance = content::SiteInstance::CreateForFixedStoragePartition(
        profile, GURL(),
        content::StoragePartitionConfig::Create(profile, "rain-workspace",
                                                storage_key,
                                                /*in_memory=*/false));
  }
  return WebContentsState::RestoreContentsFromByteBuffer(
             profile, span, saved_state_version, initially_hidden, no_renderer,
             site_instance.get())
      .release();''')

F = 'chrome/browser/ui/android/tab_model/android_live_tab_context.cc'
patch(F, '''#include "content/public/browser/restore_type.h"
''', '''#include "content/public/browser/restore_type.h"
#include "content/public/browser/web_contents.h"
''' + SITE_INSTANCE_INCLUDES)
patch(F, '''sessions::LiveTab* AndroidLiveTabContext::AddRestoredTab(
''', INHERIT_HELPER + '''sessions::LiveTab* AndroidLiveTabContext::AddRestoredTab(
''')
patch(F, '''  auto params = content::WebContents::CreateParams(profile);
  params.desired_renderer_state =''', '''  auto params = content::WebContents::CreateParams(
      profile,
      RainWorkspaceSiteInstance(profile, tab_model_->GetActiveWebContents()));
  params.desired_renderer_state =''')

F = 'chrome/browser/ui/android/browser_navigator_android.cc'
patch(F, '''#include "content/public/browser/web_contents.h"
''', '''#include "content/public/browser/web_contents.h"
''' + SITE_INSTANCE_INCLUDES)
patch(F, '''// Helper to create a new tab.
''', INHERIT_HELPER + '''// Helper to create a new tab.
''')
patch(F, '''    content::WebContents::CreateParams create_params(
        params->initiating_profile);
    web_contents = content::WebContents::Create(create_params);''', '''    content::WebContents* rain_from = params->source_contents;
    if (!rain_from) {
      rain_from = tab_model->GetActiveWebContents();
    }
    content::WebContents::CreateParams create_params(
        params->initiating_profile,
        RainWorkspaceSiteInstance(params->initiating_profile, rain_from));
    web_contents = content::WebContents::Create(create_params);''')

# A window opened with noopener stays in the opener's workspace storage.
F = 'content/browser/web_contents/web_contents_impl.cc'
patch(F, '''      site_instance = SiteInstance::Create(GetBrowserContext());''', '''      // Rain: keep a noopener window in the opener's workspace storage.
      site_instance =
          partition_config.is_default()
              ? SiteInstance::Create(GetBrowserContext())
              : SiteInstance::CreateForFixedStoragePartition(
                    GetBrowserContext(), GURL(), partition_config);''')

# Prerendering happens in the storage of the page or tab that asked for it.
F = 'content/browser/preloading/prerender/prerender_host.cc'
patch(F, '''#include "content/public/browser/preloading_trigger_type.h"
''', '''#include "content/public/browser/preloading_trigger_type.h"
#include "content/public/browser/render_process_host.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/storage_partition_config.h"
''')
patch(F, '''            : SiteInstanceImpl::Create(web_contents.GetBrowserContext());

    if (ShouldAllowProcessReuse() &&''', '''            : SiteInstanceImpl::Create(web_contents.GetBrowserContext());

    // Rain: prerender in the workspace storage of the page or tab that asked
    // for it.
    {
      RenderFrameHostImpl* rain_source = web_contents.GetPrimaryMainFrame();
      if (attributes.initiator_frame_token.has_value()) {
        if (RenderFrameHostImpl* rain_initiator =
                RenderFrameHostImpl::FromFrameToken(
                    attributes.initiator_process_id,
                    attributes.initiator_frame_token.value())) {
          rain_source = rain_initiator;
        }
      }
      const StoragePartitionConfig& rain_config =
          rain_source->GetProcess()->GetStoragePartition()->GetConfig();
      if (rain_config.partition_domain() == "rain-workspace") {
        site_instance = SiteInstanceImpl::CreateForFixedStoragePartition(
            web_contents.GetBrowserContext(), attributes.prerendering_url,
            rain_config);
      }
    }

    if (ShouldAllowProcessReuse() &&''')

# Extensions' webRequest and declarativeNetRequest also watch workspace tabs
# that were open before the extension started listening.
F = 'extensions/browser/api/web_request/web_request_api.cc'
patch(F, '''void WebRequestAPI::ResetURLLoaderFactories() {
  browser_context_->GetDefaultStoragePartition()->ResetURLLoaderFactories();''', '''void WebRequestAPI::ResetURLLoaderFactories() {
  // Rain: every workspace has its own storage partition.
  browser_context_->ForEachLoadedStoragePartition(
      [](content::StoragePartition* partition) {
        partition->ResetURLLoaderFactories();
      });''')

# --------------------------------------------------------------------- history

F = 'chrome/browser/history/history_tab_helper.cc'
patch(F, '''#include "content/public/browser/render_frame_host.h"
''', '''#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/storage_partition_config.h"
''')
patch(F, '''  // TODO(crbug.com/434976953): Move TaskId to be accessible by
''', '''  // Rain: visits made in a workspace's own storage are tagged with that
  // workspace, so each workspace shows its own history.
  std::optional<std::string> rain_app_id = app_id_;
  const content::StoragePartitionConfig& rain_config =
      web_contents()->GetPrimaryMainFrame()->GetStoragePartition()->GetConfig();
  if (rain_config.partition_domain() == "rain-workspace") {
    rain_app_id = "rain-ws:" + rain_config.partition_name();
  }

  // TODO(crbug.com/434976953): Move TaskId to be accessible by
''')
patch(F, '''      app_id_, std::move(context_annotations),''',
      '''      rain_app_id, std::move(context_annotations),''')

# The filter "rain-ws:" means: every visit not tagged with another workspace.
F = 'components/history/core/browser/visit_database.cc'
patch(F, '''    where_clauses.push_back("visits.app_id = ?");''', '''    // Rain: "rain-ws:" is the workspace that uses the default storage. It
    // shows every visit that isn't tagged with another workspace.
    where_clauses.push_back(
        *options.app_id == "rain-ws:"
            ? "(visits.app_id IS NULL OR visits.app_id NOT LIKE ? || '%')"
            : "visits.app_id = ?");''')

# Workspace tags are not apps: keep them out of the history page's app filter.
patch(F, '''      "WHERE app_id != '' ORDER BY visit_time DESC"));''',
      '''      "WHERE app_id != '' AND app_id NOT LIKE 'rain-ws:%' "
      "ORDER BY visit_time DESC"));''')

F = 'chrome/android/java/src/org/chromium/chrome/browser/history/HistoryAdapter.java'
patch(F, '''    private @Nullable String mAppId;
''', '''    private @Nullable String mAppId;
    // Rain: the history of the current workspace, used when no app is chosen.
    @Nullable String mRainWorkspaceFilter;
''')
patch(F, '''                new QueryOptions(
                        mAppId,''', '''                new QueryOptions(
                        mAppId != null ? mAppId : mRainWorkspaceFilter,''')

F = 'chrome/android/java/src/org/chromium/chrome/browser/history/HistoryContentManager.java'
patch(F, '''        mHistoryAdapter.setAppId(mAppId);
        mHistoryAdapter.startLoadingItems();''', '''        mHistoryAdapter.setAppId(mAppId);
        mHistoryAdapter.mRainWorkspaceFilter =
                org.chromium.chrome.browser.multiwindow.RainWorkspaces.getHistoryFilter(
                        mActivity);
        mHistoryAdapter.startLoadingItems();''')

# On phones the history page is its own activity; tell it which workspace it's for.
F = 'chrome/android/java/src/org/chromium/chrome/browser/history/HistoryManagerUtils.java'
patch(F, '''            intent.putExtra(IntentHandler.EXTRA_PARENT_COMPONENT, activity.getComponentName());
''', '''            intent.putExtra(IntentHandler.EXTRA_PARENT_COMPONENT, activity.getComponentName());
            intent.putExtra(
                    org.chromium.chrome.browser.multiwindow.RainWorkspaces.EXTRA_HISTORY_FILTER,
                    org.chromium.chrome.browser.multiwindow.RainWorkspaces.getHistoryFilter(
                            activity));
''')

# Content keeps a fixed StoragePartition inside each SiteInstance's SiteInfo.
# Empty-document URLs (about:blank, and the native NTP's chrome-native:) leave
# a new SiteInstance unassigned, which loses that StoragePartition: the NTP of a
# new workspace window then lands in the default storage, and what is opened
# from it stays there. Like guests, fixed-partition BrowsingInstances always
# assign a site.
F = 'content/browser/browsing_instance.cc'
patch(F, '''  if (SiteInstanceImpl::ShouldAssignSiteForUrlInfo(url_info) ||
      isolation_context_.is_guest()) {''', '''  if (SiteInstanceImpl::ShouldAssignSiteForUrlInfo(url_info) ||
      isolation_context_.is_guest() ||
      // Rain: keep a workspace's fixed storage for empty-document URLs too.
      is_fixed_storage_partition_) {''')

if failed:
    sys.exit('storage_history.py: some patches did not apply')
