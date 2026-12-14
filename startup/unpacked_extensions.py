#!/usr/bin/env python3
# Rain Browser: faster launch with an unpacked extension loaded from shared storage.
#
# Chromium re-reads every unpacked extension from disk at launch, on the UI thread,
# before the first page can show. An extension picked with "Load unpacked" from a
# folder like Download/ lives behind Android's document provider, so every file it
# touches (manifest, icons, the messages.json of every language) is several binder
# calls. For uBlock Origin that kept the splash screen up for 13 to 19 seconds.
#
# Now such an extension starts from the copy of its manifest saved in prefs, like an
# installed one. Its files are still read from the folder when they are used, and
# "Reload" in chrome://extensions still re-reads the manifest after editing it.
# Run from chromium/src by patch.sh.

import sys


def patch(path, old, new, marker, expected=1):
    with open(path, encoding='utf-8') as f:
        text = f.read()
    if marker in text:
        print(f'already patched: {path}')
        return
    count = text.count(old)
    if count != expected:
        sys.exit(f'{path}: expected {expected} match(es), found {count}: {old[:80]!r}')
    text = text.replace(old, new)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f'patched: {path}')


PREFS = 'extensions/browser/extension_prefs.cc'

# Save the manifest of such an extension in prefs (Chromium saves it only for
# installed extensions). It's saved again whenever the extension is reloaded.
patch(PREFS,
      'void ExtensionPrefs::UpdateManifest(const Extension* extension) {\n',
      '''// Rain: whether to keep a copy of the extension's manifest in prefs. Also true
// for an unpacked extension in shared storage, so it can start without reading
// its folder (see installed_loader.cc).
static bool RainCacheManifest(const Extension* extension) {
  const bool unpacked = Manifest::IsUnpackedLocation(extension->location());
  if (!unpacked) {
    return true;
  }
#if BUILDFLAG(IS_ANDROID)
  return extension->path().IsContentUri() ||
         extension->path().IsVirtualDocumentPath();
#else
  return false;
#endif
}

void ExtensionPrefs::UpdateManifest(const Extension* extension) {
''',
      'RainCacheManifest(const Extension* extension)')

patch(PREFS,
      '  if (!Manifest::IsUnpackedLocation(extension->location())) {\n',
      '  if (RainCacheManifest(extension)) {\n',
      'if (RainCacheManifest(extension)) {',
      expected=2)

LOADER = 'chrome/browser/extensions/installed_loader.cc'

patch(LOADER,
      '#include "extensions/common/extension_l10n_util.h"\n',
      '#include "extensions/common/extension_l10n_util.h"\n'
      '#include "build/build_config.h"  // Rain\n',
      '#include "build/build_config.h"  // Rain\n')

patch(LOADER,
      '''  if (Manifest::IsUnpackedLocation(info.extension_location)) {
    return true;
  }
''',
      '''  if (Manifest::IsUnpackedLocation(info.extension_location)) {
#if BUILDFLAG(IS_ANDROID)
    // Rain: an unpacked extension in shared storage is read through the document
    // provider, which blocks the UI thread for many seconds at every launch. Start
    // it from the manifest saved in prefs instead.
    const bool rain_shared_storage = info.extension_path.IsContentUri() ||
                                     info.extension_path.IsVirtualDocumentPath();
    if (!rain_shared_storage || !info.extension_manifest ||
        IsManifestCorrupt(*info.extension_manifest) ||
        extension_l10n_util::ShouldRelocalizeManifest(
            *info.extension_manifest)) {
      return true;
    }
#else
    return true;
#endif
  }
''',
      'rain_shared_storage')
