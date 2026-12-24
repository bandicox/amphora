# Manual Vulkan driver import

Amphora can import a custom Vulkan HAL from a ZIP package or a standalone shared library. Imports are copied into the app-private `files/amphora/vulkan-drivers/` directory and can be selected separately for each game in that game's Settings screen.

## Supported inputs

- A ZIP archive with a root-level `driver.json` manifest and ARM64 ELF shared libraries.
- A standalone file named `libvulkan_*.so`.

The importer uses Android's Storage Access Framework. It does not require broad shared-storage permission.

## ZIP layout

Example:

```text
my-driver.zip
├── driver.json
├── lib/
│   ├── libvulkan_panfrost.so
│   └── optional-dependency.so
└── LICENSE.txt
```

The root manifest is JSON:

```json
{
  "schemaVersion": 1,
  "name": "Custom PanVK build",
  "version": "4.0.1",
  "abi": "arm64-v8a",
  "entry": "lib/libvulkan_panfrost.so",
  "minApi": 30,
  "supportedGpu": ["Mali-G57"]
}
```

Required fields are `schemaVersion` (currently `1`), `name`, `version`, `abi` (must be `arm64-v8a`), and `entry` (a relative path to the Vulkan HAL `.so`). `minApi` and `supportedGpu` are optional descriptive constraints. Every shared library in the archive must be ELF64, little-endian, and AArch64.

Only `.so` files, the manifest, and text files whose names begin with `LICENSE` or `README` are accepted. The importer rejects absolute paths, parent-directory traversal, backslashes, duplicate paths, and packages exceeding its file-count or size limits. The archive may contain at most 128 entries, 24 shared libraries, 256 MiB compressed input, and 384 MiB expanded content. Individual shared libraries are limited to 128 MiB.

## Selection

Open a game's Settings screen, use **Import driver (.zip / .so)**, choose a package, then press **Use** for that imported driver. The screen sets that game's Vulkan driver preference to **Imported driver**. Choosing Auto, PanVK, Turnip, or Vulkan Wrapper clears the imported-driver selection for that game. Removing a package clears any game selections that reference it.

## Compatibility limits

The importer performs archive-safety checks, size checks, SHA-256 fingerprinting of the entry HAL, and basic ELF header validation. It does **not** parse or verify the complete Android Vulkan HAL export table, prove that all `DT_NEEDED` dependencies can be resolved, establish GPU compatibility, or execute a Vulkan load test. A successful import only means the package passed the import checks.

Use drivers built for the target Android/Bionic environment and GPU. An imported driver may still fail to load, render incorrectly, crash a game, or perform worse than the bundled backend. The session must be tested on the target device. Amphora isolates custom-driver shader and D3D caches from its bundled backends.
