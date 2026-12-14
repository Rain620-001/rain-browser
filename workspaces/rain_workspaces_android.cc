// Rain Browser workspaces: erasing a deleted workspace.
//
// Each workspace (except the main one) keeps its cookies, site storage and
// cache in its own storage partition ("rain-workspace", <storage key>), and its
// visits are tagged "rain-ws:<storage key>" in the history database (see
// storage_history.py). When a workspace is deleted from the Inactive list of the
// Workspaces dialog, RainWorkspaces.java calls this to erase all of that.
// workspaces.sh copies this file to chrome/browser/android/.

#include <string>

#include "base/android/jni_string.h"
#include "base/functional/callback_helpers.h"
#include "base/no_destructor.h"
#include "base/task/cancelable_task_tracker.h"
#include "base/time/time.h"
#include "chrome/browser/history/history_service_factory.h"
#include "chrome/browser/profiles/profile.h"
#include "chrome/browser/profiles/profile_manager.h"
#include "components/history/core/browser/history_service.h"
#include "components/keyed_service/core/service_access_type.h"
#include "content/public/browser/storage_partition.h"
#include "content/public/browser/storage_partition_config.h"
#include "services/network/public/mojom/clear_data_filter.mojom.h"
#include "services/network/public/mojom/cookie_manager.mojom.h"
#include "services/network/public/mojom/network_context.mojom.h"
#include "url/gurl.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "chrome/android/chrome_jni_headers/RainWorkspaces_jni.h"

static void JNI_RainWorkspaces_EraseWorkspaceData(
    JNIEnv* env,
    const std::string& storage_key) {
  // The default storage belongs to the main workspace, which is never erased.
  if (storage_key.empty()) {
    return;
  }
  Profile* profile = ProfileManager::GetLastUsedProfile();
  if (!profile) {
    return;
  }
  profile = profile->GetOriginalProfile();

  // Cookies, site storage, service workers, cache and code cache. The
  // partition is loaded if it isn't already, so an inactive workspace is
  // erased too.
  content::StoragePartition* partition = profile->GetStoragePartition(
      content::StoragePartitionConfig::Create(profile, "rain-workspace",
                                              storage_key,
                                              /*in_memory=*/false),
      /*can_create=*/true);
  if (partition) {
    partition->ClearData(content::StoragePartition::REMOVE_DATA_MASK_ALL,
                         /*filter_builder=*/nullptr,
                         content::StoragePartition::StorageKeyPolicyMatcherFunction(),
                         network::mojom::CookieDeletionFilter::New(),
                         /*perform_storage_cleanup=*/true, base::Time(),
                         base::Time::Max(), base::DoNothing());
    partition->GetNetworkContext()->ClearHttpCache(
        base::Time(), base::Time::Max(), /*filter=*/nullptr,
        base::DoNothing());
    partition->ClearCodeCaches(base::Time(), base::Time::Max(),
                               base::RepeatingCallback<bool(const GURL&)>(),
                               base::DoNothing());
  }

  // The workspace's history.
  history::HistoryService* history = HistoryServiceFactory::GetForProfile(
      profile, ServiceAccessType::EXPLICIT_ACCESS);
  if (history) {
    static base::NoDestructor<base::CancelableTaskTracker> tracker;
    history->ExpireHistoryBetween(
        /*restrict_urls=*/{}, "rain-ws:" + storage_key, base::Time(),
        base::Time::Max(), /*user_initiated=*/true, base::DoNothing(),
        tracker.get());
  }
}

// "Delete on exit" (RainExit.java): cookies and site storage and/or the cache
// of a workspace with its own storage. History is deleted for all workspaces at
// once by the browser's own data clearing.
static void JNI_RainWorkspaces_ClearWorkspaceStorage(
    JNIEnv* env,
    const std::string& storage_key,
    bool site_data,
    bool cache) {
  if (storage_key.empty()) {
    return;
  }
  Profile* profile = ProfileManager::GetLastUsedProfile();
  if (!profile) {
    return;
  }
  profile = profile->GetOriginalProfile();
  content::StoragePartition* partition = profile->GetStoragePartition(
      content::StoragePartitionConfig::Create(profile, "rain-workspace",
                                              storage_key,
                                              /*in_memory=*/false),
      /*can_create=*/true);
  if (!partition) {
    return;
  }
  if (site_data) {
    partition->ClearData(
        content::StoragePartition::REMOVE_DATA_MASK_ALL,
        /*filter_builder=*/nullptr,
        content::StoragePartition::StorageKeyPolicyMatcherFunction(),
        network::mojom::CookieDeletionFilter::New(),
        /*perform_storage_cleanup=*/true, base::Time(), base::Time::Max(),
        base::DoNothing());
  }
  if (cache) {
    partition->GetNetworkContext()->ClearHttpCache(
        base::Time(), base::Time::Max(), /*filter=*/nullptr,
        base::DoNothing());
    partition->ClearCodeCaches(base::Time(), base::Time::Max(),
                               base::RepeatingCallback<bool(const GURL&)>(),
                               base::DoNothing());
  }
}

// rain_workspace_filter_android.cc
void RainSetActiveWorkspace(const std::string& storage_key);

static void JNI_RainWorkspaces_SetActiveWorkspace(
    JNIEnv* env,
    const std::string& storage_key) {
  RainSetActiveWorkspace(storage_key);
}

DEFINE_JNI(RainWorkspaces)
