#!/usr/bin/env python3
# Workspaces: keep each workspace's history to itself outside the History page.
# Address bar suggestions, the new tab page's most visited shortcuts and Recent
# tabs only show what the workspace on screen visited or closed. The filtering
# lives in rain_workspace_filter_android.cc; this adds the hooks it uses.
# Run from chromium/src (workspaces.sh runs it).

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


patch('chrome/browser/android/BUILD.gn',
      '      "rain_workspaces_android.cc",\n',
      '      "rain_workspaces_android.cc",\n'
      '      "rain_workspace_filter_android.cc",\n',
      '"rain_workspace_filter_android.cc"')

# --- Address bar -------------------------------------------------------------------

AC = 'components/omnibox/browser/autocomplete_controller.cc'
patch(AC,
      'void AutocompleteController::AggregateNewMatches() {\n',
      '''// Rain: set by the browser to hide (or trim) matches from the history of other
// workspaces. Returns false to drop a match.
bool (*g_rain_omnibox_match_filter)(AutocompleteMatch&) = nullptr;

void AutocompleteController::AggregateNewMatches() {
''',
      'g_rain_omnibox_match_filter)(AutocompleteMatch&) = nullptr;')

patch(AC,
      '''    size_t match_index = internal_result_.size();
    internal_result_.AppendMatches(provider->matches());
''',
      '''    size_t match_index = internal_result_.size();
    if (g_rain_omnibox_match_filter) {
      ACMatches rain_matches;
      for (const AutocompleteMatch& rain_match : provider->matches()) {
        AutocompleteMatch copy(rain_match);
        if (g_rain_omnibox_match_filter(copy)) {
          rain_matches.push_back(std::move(copy));
        }
      }
      internal_result_.AppendMatches(rain_matches);
    } else {
      internal_result_.AppendMatches(provider->matches());
    }
''',
      'ACMatches rain_matches;')

# --- New tab page shortcuts --------------------------------------------------------

MVS = 'components/ntp_tiles/most_visited_sites.cc'
patch(MVS,
      'void MostVisitedSites::OnMostVisitedURLsAvailable(\n',
      '''}  // namespace ntp_tiles

// Rain: set by the browser to hide the pages other workspaces visited.
bool (*g_rain_ntp_tile_filter)(const GURL&) = nullptr;

namespace ntp_tiles {

void MostVisitedSites::OnMostVisitedURLsAvailable(
''',
      'bool (*g_rain_ntp_tile_filter)(const GURL&) = nullptr;')

patch(MVS,
      '''  size_t num_tiles = std::min(visited_list.size(), GetMaxNumSites());
  for (size_t i = 0; i < num_tiles; ++i) {
    const history::MostVisitedURL& visited = visited_list[i];
    if (visited.url.is_empty()) {
      break;  // This is the signal that there are no more real visited sites.
    }
''',
      '''  // Rain: with workspaces, skip the pages of other workspaces and keep going.
  size_t num_tiles = g_rain_ntp_tile_filter
                         ? visited_list.size()
                         : std::min(visited_list.size(), GetMaxNumSites());
  for (size_t i = 0; i < num_tiles; ++i) {
    if (tiles.size() >= GetMaxNumSites()) {
      break;
    }
    const history::MostVisitedURL& visited = visited_list[i];
    if (visited.url.is_empty()) {
      break;  // This is the signal that there are no more real visited sites.
    }
    if (g_rain_ntp_tile_filter && !g_rain_ntp_tile_filter(visited.url)) {
      continue;
    }
''',
      'if (g_rain_ntp_tile_filter && !g_rain_ntp_tile_filter(visited.url))')

# --- Recent tabs: tag closed tabs with their workspace --------------------------------

LTC = 'chrome/browser/ui/android/tab_model/android_live_tab_context.cc'
patch(LTC,
      '''std::map<std::string, std::string> AndroidLiveTabContext::GetExtraDataForTab(
''',
      '''// Rain: rain_workspace_filter_android.cc.
std::string RainWorkspaceKeyForWebContents(content::WebContents* web_contents);

namespace {
// Rain: the workspace of a window's tabs (they all share one).
std::string RainWorkspaceKeyForTabModel(TabModel* model) {
  if (!model) {
    return std::string();
  }
  for (int i = 0; i < model->GetTabCount(); ++i) {
    if (content::WebContents* contents = model->GetWebContentsAt(i)) {
      return RainWorkspaceKeyForWebContents(contents);
    }
  }
  return std::string();
}
}  // namespace

std::map<std::string, std::string> AndroidLiveTabContext::GetExtraDataForTab(
''',
      'RainWorkspaceKeyForTabModel(TabModel* model)')

patch(LTC,
      '''  std::map<std::string, std::string> extra_data;
  TabAndroid* tab_android = tab_model_->GetTabAt(index);
  if (tab_android) {
    glic::PopulateGlicExtraData(tab_android, &extra_data);
  }
  return extra_data;
}
''',
      '''  std::map<std::string, std::string> extra_data;
  TabAndroid* tab_android = tab_model_->GetTabAt(index);
  if (tab_android) {
    glic::PopulateGlicExtraData(tab_android, &extra_data);
  }
  // Rain: the workspace the tab was closed in, for Recent tabs.
  extra_data["rain_ws"] =
      tab_android && tab_android->web_contents()
          ? RainWorkspaceKeyForWebContents(tab_android->web_contents())
          : RainWorkspaceKeyForTabModel(tab_model_);
  return extra_data;
}
''',
      'extra_data["rain_ws"] =')

patch(LTC,
      '''AndroidLiveTabContext::GetExtraDataForWindow() const {
  return std::map<std::string, std::string>();
}
''',
      '''AndroidLiveTabContext::GetExtraDataForWindow() const {
  // Rain: the workspace the window was closed in, for Recent tabs.
  return std::map<std::string, std::string>(
      {{"rain_ws", RainWorkspaceKeyForTabModel(tab_model_)}});
}
''',
      '{{"rain_ws", RainWorkspaceKeyForTabModel(tab_model_)}}')

HTS = 'chrome/browser/android/historical_tab_saver.cc'
patch(HTS,
      '#include "chrome/browser/android/historical_tab_saver.h"\n',
      '''#include "chrome/browser/android/historical_tab_saver.h"

#include <string>

#include "components/sessions/core/session_id.h"

namespace content {
class WebContents;
}
namespace sessions {
class TabRestoreService;
}
// Rain: rain_workspace_filter_android.cc.
std::string RainWorkspaceKeyForWebContents(content::WebContents* web_contents);
void RainTagClosedTab(sessions::TabRestoreService* service,
                      SessionID id,
                      const std::string& storage_key);
''',
      'void RainTagClosedTab(sessions::TabRestoreService* service,')

patch(HTS,
      '''  return service->CreateHistoricalTab(
      sessions::ContentLiveTab::GetOrCreateForWebContents(
          scoped_web_contents->web_contents()),
      index);
}
''',
      '''  // Rain: a tab still loaded knows its workspace; a restored copy doesn't.
  std::string rain_key = RainWorkspaceKeyForWebContents(
      tab_android->web_contents() ? tab_android->web_contents()
                                  : scoped_web_contents->web_contents());
  std::optional<SessionID> rain_id = service->CreateHistoricalTab(
      sessions::ContentLiveTab::GetOrCreateForWebContents(
          scoped_web_contents->web_contents()),
      index);
  if (rain_id) {
    RainTagClosedTab(service, *rain_id, rain_key);
  }
  return rain_id;
}
''',
      'RainTagClosedTab(service, *rain_id, rain_key);')

# --- Recent tabs: only list the workspace on screen ----------------------------------

RCB = 'chrome/browser/android/recently_closed_tabs_bridge.cc'
patch(RCB,
      '#include "chrome/browser/android/recently_closed_tabs_bridge.h"\n',
      '''#include "chrome/browser/android/recently_closed_tabs_bridge.h"

#include "components/sessions/core/tab_restore_types.h"

// Rain: rain_workspace_filter_android.cc.
bool RainShowClosedEntry(const sessions::tab_restore::Entry& entry);
''',
      'bool RainShowClosedEntry(const sessions::tab_restore::Entry& entry);')

patch(RCB,
      '''       ++added_count) {
    if (it.IsCurrentEntryTab()) {
      AddTabToEntries(env, *it, jentries);
''',
      '''       ++added_count) {
    // Rain: skip what other workspaces closed.
    if (!RainShowClosedEntry(**it.CurrentEntry())) {
      auto rain_entry = it.CurrentEntry();
      while (it != TabIterator::end(entries) &&
             it.CurrentEntry() == rain_entry) {
        ++it;
      }
      --added_count;
      continue;
    }
    if (it.IsCurrentEntryTab()) {
      AddTabToEntries(env, *it, jentries);
''',
      'if (!RainShowClosedEntry(**it.CurrentEntry())) {')

# --- Bookmarks: only the workspace on screen's bookmarks ----------------------------

BB = 'chrome/browser/bookmarks/android/bookmark_bridge.cc'
patch(BB,
      '#include "chrome/browser/bookmarks/android/bookmark_bridge.h"\n',
      '''#include "chrome/browser/bookmarks/android/bookmark_bridge.h"

namespace bookmarks {
class BookmarkModel;
class BookmarkNode;
}  // namespace bookmarks
// Rain: rain_workspace_filter_android.cc.
bool RainBookmarkVisible(const bookmarks::BookmarkModel* model,
                         const bookmarks::BookmarkNode* node);
''',
      'bool RainBookmarkVisible(const bookmarks::BookmarkModel* model,')

# Lists, search and bookmark types all go through IsReachable.
patch(BB,
      '''bool BookmarkBridge::IsReachable(const BookmarkNode* node) const {
''',
      '''bool BookmarkBridge::IsReachable(const BookmarkNode* node) const {
  // Rain: bookmarks of other workspaces aren't shown.
  if (!RainBookmarkVisible(bookmark_model_, node)) {
    return false;
  }
''',
      '// Rain: bookmarks of other workspaces aren\'t shown.')

patch(BB,
      '''  const BookmarkNode* node = GetNodeByID(id, type);
  return static_cast<int32_t>(node->children().size());
''',
      '''  const BookmarkNode* node = GetNodeByID(id, type);
  // Rain: count only this workspace's bookmarks.
  return static_cast<int32_t>(std::ranges::count_if(
      node->children(), [this](const auto& child) {
        return RainBookmarkVisible(bookmark_model_, child.get());
      }));
''',
      '// Rain: count only this workspace\'s bookmarks.')

patch(BB,
      '''  const BookmarkNode* child =
      parent->children()[static_cast<size_t>(index)].get();
''',
      '''  // Rain: the index counts only this workspace's bookmarks.
  const BookmarkNode* child = nullptr;
  int32_t rain_index = index;
  for (const auto& rain_child : parent->children()) {
    if (RainBookmarkVisible(bookmark_model_, rain_child.get()) &&
        rain_index-- == 0) {
      child = rain_child.get();
      break;
    }
  }
  if (!child) {
    child = parent->children()[static_cast<size_t>(index)].get();
  }
''',
      '// Rain: the index counts only this workspace\'s bookmarks.')

patch(BB,
      '''          partner_bookmarks_shim_->GetTitle(child.get()).empty())
        continue;
''',
      '''          partner_bookmarks_shim_->GetTitle(child.get()).empty())
        continue;
      // Rain: count only this workspace's bookmarks.
      if (!RainBookmarkVisible(bookmark_model_, child.get())) {
        continue;
      }
''',
      '''      // Rain: count only this workspace's bookmarks.
      if (!RainBookmarkVisible(bookmark_model_, child.get())) {''')

patch(BB,
      '''      if (child->is_folder() &&
          !managed_bookmark_service_->IsNodeManaged(child.get())) {
''',
      '''      if (child->is_folder() &&
          !managed_bookmark_service_->IsNodeManaged(child.get()) &&
          RainBookmarkVisible(bookmark_model_, child.get())) {
''',
      '''          RainBookmarkVisible(bookmark_model_, child.get())) {''')

# The star in the menu: bookmarked in this workspace only.
patch(BB,
      '''    // Skip any managed nodes because they're not user bookmarks.
    if (managed->IsNodeManaged(node)) {
      continue;
    }
''',
      '''    // Skip any managed nodes because they're not user bookmarks.
    if (managed->IsNodeManaged(node)) {
      continue;
    }
    // Rain: or bookmarks of other workspaces.
    if (!RainBookmarkVisible(bookmark_model_, node)) {
      continue;
    }
''',
      '// Rain: or bookmarks of other workspaces.')
