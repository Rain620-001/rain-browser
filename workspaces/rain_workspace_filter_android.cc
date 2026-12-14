// Rain Browser workspaces: each workspace's history stays out of the others
// everywhere, not only on the History page.
//
// Visits are tagged with their workspace (storage_history.py). The workspace on
// screen (RainWorkspaces.java calls RainSetActiveWorkspace when a window is
// resumed) loads the list of pages it has visited. Then:
//  - the address bar hides history-based suggestions (visited pages, past
//    searches, shortcuts, most visited tiles) for pages this workspace didn't
//    visit (autocomplete_controller.cc calls RainFilterOmniboxMatch);
//  - the new tab page's most visited shortcuts do the same
//    (most_visited_sites.cc calls RainAllowNtpTile);
//  - closed tabs are tagged with their workspace ("rain_ws") and Recent tabs
//    only lists those of the workspace on screen (recently_closed_tabs_bridge.cc
//    calls RainShowClosedEntry);
//  - new bookmarks and folders are tagged with their workspace ("rain_ws" meta
//    info) and Bookmarks only shows those of the workspace on screen
//    (bookmark_bridge.cc calls RainBookmarkVisible). Bookmarks made before
//    workspaces were tagged belong to Workspace 1.
// workspaces.sh copies this file to chrome/browser/android/.

#include <map>
#include <optional>
#include <string>
#include <unordered_set>
#include <vector>

#include "base/functional/bind.h"
#include "base/functional/callback_helpers.h"
#include "base/memory/raw_ptr.h"
#include "base/no_destructor.h"
#include "base/scoped_observation.h"
#include "base/strings/string_util.h"
#include "base/strings/utf_string_conversions.h"
#include "base/task/cancelable_task_tracker.h"
#include "chrome/browser/bookmarks/bookmark_model_factory.h"
#include "chrome/browser/history/history_service_factory.h"
#include "chrome/browser/profiles/profile.h"
#include "chrome/browser/profiles/profile_manager.h"
#include "chrome/browser/search_engines/template_url_service_factory.h"
#include "components/bookmarks/browser/base_bookmark_model_observer.h"
#include "components/bookmarks/browser/bookmark_model.h"
#include "components/bookmarks/browser/bookmark_node.h"
#include "components/history/core/browser/history_service.h"
#include "components/history/core/browser/history_service_observer.h"
#include "components/history/core/browser/history_types.h"
#include "components/keyed_service/core/service_access_type.h"
#include "components/omnibox/browser/autocomplete_match.h"
#include "components/omnibox/browser/autocomplete_match_type.h"
#include "components/omnibox/browser/autocomplete_provider.h"
#include "components/search_engines/template_url.h"
#include "components/search_engines/template_url_service.h"
#include "components/sessions/core/session_id.h"
#include "components/sessions/core/tab_restore_service.h"
#include "components/sessions/core/tab_restore_types.h"
#include "content/public/browser/render_frame_host.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/storage_partition_config.h"
#include "content/public/browser/web_contents.h"
#include "net/base/url_util.h"
#include "url/gurl.h"

// Hooks defined in components/ (see workspaces/isolate_history.py).
extern bool (*g_rain_omnibox_match_filter)(AutocompleteMatch&);
extern bool (*g_rain_ntp_tile_filter)(const GURL&);

namespace {

using omnibox::AutocompleteMatchType;

constexpr char kHistoryTagPrefix[] = "rain-ws:";
constexpr char kClosedTabKey[] = "rain_ws";

std::string KeyOfAppId(const std::optional<std::string>& app_id) {
  if (app_id && base::StartsWith(*app_id, kHistoryTagPrefix)) {
    return app_id->substr(sizeof(kHistoryTagPrefix) - 1);
  }
  return std::string();
}

std::u16string NormalizeTerms(const std::u16string& terms) {
  return base::ToLowerASCII(base::CollapseWhitespace(terms, true));
}

// The pages and searches of the workspace on screen.
class WorkspaceHistory : public history::HistoryServiceObserver {
 public:
  static WorkspaceHistory* Get() {
    static base::NoDestructor<WorkspaceHistory> instance;
    return instance.get();
  }

  WorkspaceHistory(const WorkspaceHistory&) = delete;
  WorkspaceHistory& operator=(const WorkspaceHistory&) = delete;

  void SetActive(const std::string& key) {
    enabled_ = true;
    if (key == active_ && (loaded_ || loading_)) {
      return;
    }
    active_ = key;
    Reload();
  }

  bool enabled() const { return enabled_; }
  const std::string& active() const { return active_; }

  // Until the list is loaded, nothing counts as visited.
  bool HasUrl(const GURL& url) const {
    if (!loaded_ || !url.is_valid()) {
      return false;
    }
    if (urls_.count(url.spec())) {
      return true;
    }
    if (url.has_ref()) {
      GURL::Replacements no_ref;
      no_ref.ClearRef();
      return urls_.count(url.ReplaceComponents(no_ref).spec()) > 0;
    }
    return false;
  }

  bool HasTerms(const std::u16string& terms) const {
    return loaded_ && !terms.empty() && terms_.count(NormalizeTerms(terms)) > 0;
  }

 private:
  friend class base::NoDestructor<WorkspaceHistory>;

  WorkspaceHistory() = default;
  ~WorkspaceHistory() override = default;

  static Profile* GetProfile() {
    Profile* profile = ProfileManager::GetLastUsedProfileIfLoaded();
    return profile ? profile->GetOriginalProfile() : nullptr;
  }

  void Reload() {
    tracker_.TryCancelAll();
    loaded_ = false;
    loading_ = false;
    urls_.clear();
    terms_.clear();
    Profile* profile = GetProfile();
    if (!profile) {
      return;
    }
    history::HistoryService* history = HistoryServiceFactory::GetForProfile(
        profile, ServiceAccessType::EXPLICIT_ACCESS);
    if (!history) {
      return;
    }
    if (!observation_.IsObserving()) {
      observation_.Observe(history);
    }
    loading_ = true;
    history::QueryOptions options;
    options.max_count = 0;  // Everything.
    options.duplicate_policy = history::QueryOptions::REMOVE_ALL_DUPLICATES;
    options.app_id = std::string(kHistoryTagPrefix) + active_;
    history->QueryHistory(
        std::u16string(), options,
        base::BindOnce(&WorkspaceHistory::OnLoaded, base::Unretained(this),
                       active_),
        &tracker_);
  }

  void OnLoaded(std::string key, history::QueryResults results) {
    if (key != active_) {
      return;
    }
    for (const history::URLResult& result : results) {
      Add(result.url());
    }
    loaded_ = true;
    loading_ = false;
  }

  void Add(const GURL& url) {
    if (!url.is_valid()) {
      return;
    }
    urls_.insert(url.spec());
    if (!url.has_query()) {
      return;
    }
    // Past searches, to match the address bar's search suggestions.
    std::string q;
    if (net::GetValueForKeyInQuery(url, "q", &q) && !q.empty()) {
      terms_.insert(NormalizeTerms(base::UTF8ToUTF16(q)));
    }
    Profile* profile = GetProfile();
    TemplateURLService* service =
        profile ? TemplateURLServiceFactory::GetForProfile(profile) : nullptr;
    const TemplateURL* engine =
        service ? service->GetDefaultSearchProvider() : nullptr;
    std::u16string terms;
    if (engine &&
        engine->ExtractSearchTermsFromURL(url, service->search_terms_data(),
                                          &terms) &&
        !terms.empty()) {
      terms_.insert(NormalizeTerms(terms));
    }
  }

  // history::HistoryServiceObserver:
  void OnURLVisited(history::HistoryService* history_service,
                    const history::VisitedURLInfo& info) override {
    if ((loaded_ || loading_) && KeyOfAppId(info.visit_row.app_id) == active_) {
      Add(info.url_row.url());
    }
  }

  void OnHistoryDeletions(history::HistoryService* history_service,
                          const history::DeletionInfo& deletion_info) override {
    if (enabled_) {
      Reload();
    }
  }

  void HistoryServiceBeingDeleted(
      history::HistoryService* history_service) override {
    tracker_.TryCancelAll();
    observation_.Reset();
    loaded_ = false;
    loading_ = false;
  }

  bool enabled_ = false;
  bool loaded_ = false;
  bool loading_ = false;
  std::string active_;
  std::unordered_set<std::string> urls_;
  std::unordered_set<std::u16string> terms_;
  base::CancelableTaskTracker tracker_;
  base::ScopedObservation<history::HistoryService,
                          history::HistoryServiceObserver>
      observation_{this};
};

// Tags each bookmark or folder added with the workspace on screen.
class BookmarkTagger : public bookmarks::BaseBookmarkModelObserver {
 public:
  static BookmarkTagger* Get() {
    static base::NoDestructor<BookmarkTagger> instance;
    return instance.get();
  }

  void Watch(bookmarks::BookmarkModel* model) {
    if (model && !observation_.IsObserving()) {
      model_ = model;
      observation_.Observe(model);
    }
  }

  // bookmarks::BaseBookmarkModelObserver:
  void BookmarkModelChanged() override {}

  void BookmarkNodeAdded(const bookmarks::BookmarkNode* parent,
                         size_t index,
                         bool added_by_user) override {
    if (!model_ || index >= parent->children().size()) {
      return;
    }
    const bookmarks::BookmarkNode* node = parent->children()[index].get();
    std::string existing;
    if (node->is_permanent_node() ||
        node->GetMetaInfo(kClosedTabKey, &existing)) {
      return;
    }
    model_->SetNodeMetaInfo(node, kClosedTabKey,
                            WorkspaceHistory::Get()->active());
  }

  void BookmarkModelBeingDeleted() override {
    observation_.Reset();
    model_ = nullptr;
  }

 private:
  friend class base::NoDestructor<BookmarkTagger>;
  BookmarkTagger() = default;
  ~BookmarkTagger() override = default;

  raw_ptr<bookmarks::BookmarkModel> model_ = nullptr;
  base::ScopedObservation<bookmarks::BookmarkModel,
                          bookmarks::BookmarkModelObserver>
      observation_{this};
};

std::string BookmarkKey(const bookmarks::BookmarkNode* node) {
  std::string key;
  node->GetMetaInfo(kClosedTabKey, &key);
  return key;
}

// A bookmark belongs to the workspace it was made in; a folder also shows
// wherever something inside it belongs.
bool BookmarkNodeVisible(const bookmarks::BookmarkNode* node,
                         const std::string& active) {
  if (node->is_permanent_node() || BookmarkKey(node) == active) {
    return true;
  }
  if (node->is_folder()) {
    for (const auto& child : node->children()) {
      if (BookmarkNodeVisible(child.get(), active)) {
        return true;
      }
    }
  }
  return false;
}

bool IsHistoryProvider(AutocompleteProvider::Type type) {
  switch (type) {
    case AutocompleteProvider::Type::kHistoryQuick:
    case AutocompleteProvider::Type::kHistoryUrl:
    case AutocompleteProvider::Type::kShortcuts:
    case AutocompleteProvider::Type::kZeroSuggestLocalHistory:
    case AutocompleteProvider::Type::kMostVisitedSites:
    case AutocompleteProvider::Type::kHistoryFuzzy:
    case AutocompleteProvider::Type::kOpenTab:
    case AutocompleteProvider::Type::kHistoryClusterProvider:
    case AutocompleteProvider::Type::kHistoryEmbeddings:
    case AutocompleteProvider::Type::kRecentlyClosedTabs:
      return true;
    default:
      return false;
  }
}

bool IsHistoryType(AutocompleteMatchType type) {
  switch (type) {
    case AutocompleteMatchType::kHistoryUrl:
    case AutocompleteMatchType::kHistoryTitle:
    case AutocompleteMatchType::kHistoryBody:
    case AutocompleteMatchType::kHistoryKeyword:
    case AutocompleteMatchType::kSearchHistory:
    case AutocompleteMatchType::kHistoryCluster:
    case AutocompleteMatchType::kHistoryEmbeddings:
    case AutocompleteMatchType::kHistoryEmbeddingsAnswer:
    case AutocompleteMatchType::kTileMostVisitedSite:
    case AutocompleteMatchType::kTileRepeatableQuery:
    case AutocompleteMatchType::kOpenTab:
    case AutocompleteMatchType::kRecentlyClosedTab:
      return true;
    default:
      return false;
  }
}

// Whether an address bar match may be shown in the workspace on screen. Tiles
// of pages it didn't visit are removed from a row of tiles.
bool FilterOmniboxMatch(AutocompleteMatch& match) {
  WorkspaceHistory* history = WorkspaceHistory::Get();
  if (!history->enabled()) {
    return true;
  }
  // Bookmark suggestions: only this workspace's bookmarks.
  if ((match.provider &&
       match.provider->type() == AutocompleteProvider::Type::kBookmark) ||
      match.type == AutocompleteMatchType::kBookmarkTitle) {
    Profile* profile = ProfileManager::GetLastUsedProfileIfLoaded();
    bookmarks::BookmarkModel* model =
        profile ? BookmarkModelFactory::GetForBrowserContext(
                      profile->GetOriginalProfile())
                : nullptr;
    if (!model || !model->loaded()) {
      return false;
    }
    for (const bookmarks::BookmarkNode* node :
         model->GetNodesByURL(match.destination_url)) {
      if (BookmarkNodeVisible(node, history->active())) {
        return true;
      }
    }
    return false;
  }
  const bool history_provider =
      match.provider && IsHistoryProvider(match.provider->type());
  if (!history_provider && !IsHistoryType(match.type)) {
    return true;
  }
  if (!match.suggest_tiles.empty()) {
    std::vector<AutocompleteMatch::SuggestTile> kept;
    for (const auto& tile : match.suggest_tiles) {
      if (tile.is_search ? history->HasTerms(tile.title)
                         : history->HasUrl(tile.url)) {
        kept.push_back(tile);
      }
    }
    match.suggest_tiles = std::move(kept);
    return !match.suggest_tiles.empty();
  }
  // What the user is typing is never hidden, unless it comes from a shortcut.
  const bool shortcut = match.provider && match.provider->type() ==
                                              AutocompleteProvider::Type::kShortcuts;
  if (!shortcut && (match.type == AutocompleteMatchType::kUrlWhatYouTyped ||
                    match.type == AutocompleteMatchType::kSearchWhatYouTyped)) {
    return true;
  }
  if (AutocompleteMatch::IsSearchType(match.type)) {
    return history->HasTerms(match.contents) ||
           history->HasUrl(match.destination_url);
  }
  return history->HasUrl(match.destination_url);
}

bool AllowNtpTile(const GURL& url) {
  WorkspaceHistory* history = WorkspaceHistory::Get();
  return !history->enabled() || history->HasUrl(url);
}

const std::map<std::string, std::string>* ClosedEntryData(
    const sessions::tab_restore::Entry& entry) {
  switch (entry.type) {
    case sessions::tab_restore::Type::TAB:
      return &static_cast<const sessions::tab_restore::Tab&>(entry).extra_data;
    case sessions::tab_restore::Type::WINDOW: {
      const auto& window =
          static_cast<const sessions::tab_restore::Window&>(entry);
      if (window.extra_data.count(kClosedTabKey) || window.tabs.empty()) {
        return &window.extra_data;
      }
      return &window.tabs.front()->extra_data;
    }
    case sessions::tab_restore::Type::GROUP: {
      const auto& group =
          static_cast<const sessions::tab_restore::Group&>(entry);
      return group.tabs.empty() ? nullptr : &group.tabs.front()->extra_data;
    }
    default:
      return nullptr;
  }
}

}  // namespace

// The storage key of the workspace a tab's page belongs to ("" = Workspace 1).
std::string RainWorkspaceKeyForWebContents(content::WebContents* web_contents) {
  if (!web_contents || !web_contents->GetPrimaryMainFrame()) {
    return std::string();
  }
  const content::StoragePartitionConfig& config =
      web_contents->GetPrimaryMainFrame()->GetStoragePartition()->GetConfig();
  return config.partition_domain() == "rain-workspace"
             ? config.partition_name()
             : std::string();
}

// Called by RainWorkspaces.java (through rain_workspaces_android.cc) when a
// workspace comes on screen.
void RainSetActiveWorkspace(const std::string& storage_key) {
  g_rain_omnibox_match_filter = &FilterOmniboxMatch;
  g_rain_ntp_tile_filter = &AllowNtpTile;
  WorkspaceHistory::Get()->SetActive(storage_key);
  if (Profile* profile = ProfileManager::GetLastUsedProfileIfLoaded()) {
    BookmarkTagger::Get()->Watch(BookmarkModelFactory::GetForBrowserContext(
        profile->GetOriginalProfile()));
  }
}

// Whether Bookmarks shows `node` in the workspace on screen. Nodes outside the
// bookmark model (reading list, partner bookmarks) are always shown.
bool RainBookmarkVisible(const bookmarks::BookmarkModel* model,
                         const bookmarks::BookmarkNode* node) {
  WorkspaceHistory* history = WorkspaceHistory::Get();
  if (!history->enabled() || !model || !node ||
      !node->HasAncestor(model->root_node())) {
    return true;
  }
  return BookmarkNodeVisible(node, history->active());
}

// Tags a closed tab with the workspace it was closed in.
void RainTagClosedTab(sessions::TabRestoreService* service,
                      SessionID id,
                      const std::string& storage_key) {
  if (!service) {
    return;
  }
  for (const auto& entry : service->entries()) {
    if (entry->id == id && entry->type == sessions::tab_restore::Type::TAB) {
      static_cast<sessions::tab_restore::Tab*>(entry.get())
          ->extra_data[kClosedTabKey] = storage_key;
      return;
    }
  }
}

// Whether Recent tabs lists `entry` in the workspace on screen. Entries from
// before workspaces were tagged count as Workspace 1's.
bool RainShowClosedEntry(const sessions::tab_restore::Entry& entry) {
  WorkspaceHistory* history = WorkspaceHistory::Get();
  if (!history->enabled()) {
    return true;
  }
  std::string key;
  if (const auto* data = ClosedEntryData(entry)) {
    auto it = data->find(kClosedTabKey);
    if (it != data->end()) {
      key = it->second;
    }
  }
  return key == history->active();
}
