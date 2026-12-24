# Amphora Compatibility Tools

Amphora's Compatibility Tools menu supports complete, separately installed runtime builds with per-game selection.

## Supported package format

Import a single XZ-compressed tar archive using either:

- **.tar.xz**
- **.txz** (the conventional filename alias for XZ-compressed tar)

The file extension is not used to determine the compression format: the importer checks the XZ magic bytes and parses the tar stream. Both extensions must contain a root-level **amphora-runtime.json** and a complete Amphora runtime tree. The manifest must declare:

- target: **android-arm64-bionic**
- abi: **arm64-v8a**
- minSdk: an Android API level supported by the device
- A unique, versioned name
- Wine metadata, loader/server paths, library paths, and exact regular-file totals

The archive is first inspected for its manifest and SHA-256 is calculated. Installation then goes through the same Rust RuntimeStore used by Amphora's managed runtime. The store verifies the archive digest and size, safely extracts it without symlinks on Android, validates the manifest and path containment, checks the exact file/byte totals, and atomically installs the runtime tree.

## GameNative / Winlator WCP packages

WCP packages are not accepted as Amphora runtime archives. Although WCP is also an XZ-compressed tar container, its root **profile.json**, Wine-specific path metadata, and **prefixPack.txz** contract differ from Amphora's **amphora-runtime.json** contract. The importer detects a root **profile.json** and reports that the package needs a dedicated adapter instead of showing a generic missing-manifest error.

Do not rename **.wcp**, **.wcp.xz**, or another package extension to **.tar.xz** to try to bypass this check. A future WCP adapter must validate the selected architecture and Bionic ELF interpreter, map the profile's loader/library paths, handle archive links safely, establish whether the runtime has the FEX components Amphora requires, and create a verified Amphora runtime manifest before installation. A format-only change is not sufficient.

## Important Proton compatibility boundary

A normal Steam Proton or Proton-GE desktop release is built for desktop Linux (typically x86-64/glibc). It is not an Android ARM64/Bionic runtime and cannot be made compatible by renaming it or placing it over Amphora's Wine directory.

A usable imported build must be produced for Amphora's Android target and include all host-side components expected by the Amphora session: loader, wineserver, Unix libraries, Wine/Proton data, and any bundled translation components. A custom Proton-derived Android build can be used only after it satisfies this runtime contract and is tested on the target device.

## Runtime behavior

- The built-in Amphora runtime remains installed and is the default.
- An imported tool is an alternative complete runtime, not a partial overlay.
- Tool selection is saved per game; other games continue using their own selection or the built-in runtime.
- Prefix templates and shader-cache setup use the selected runtime.
- The main Vulkan driver selection remains separate.
- The bundled Wine Mono add-on is not linked into a different imported Wine build, avoiding a version mismatch.
- Removing a tool is blocked while a session is active.

Manifest and archive validation do not prove that a custom Wine/Proton build launches a particular game or works with a given GPU. Device testing is still required.
