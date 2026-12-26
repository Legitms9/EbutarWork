# Distributions on demand (proot)

**Project**: VSCodroid
**Version**: 1.0-draft
**Date**: 2026-12-26

---

## 1. Decision

Offer a small catalog of Linux distributions (Debian, Alpine) that install into app
storage and open as a terminal and as the editor's workspace, run in userspace by
proot, with no root and no privilege on the device.

The editor stays where it is. The Code - OSS server in `assets/vscode-reh` is built
for the Termux Node in `jniLibs` and cannot run inside a glibc or musl guest: it
would need a second server tree, and every file access would go through ptrace. The
distribution supplies the userland, the terminal and the compiler. The workspace is
one directory both sides open.

## 2. Constraints this design answers

| Constraint | Evidence | Consequence |
|---|---|---|
| SELinux denies `execute_no_trans` on `app_data_file` for `targetSdk` 29 or higher | `docs/11-GLOSSARY.md`, and the removal of Go from `ToolchainRegistry` | A binary under `filesDir` cannot be started. proot ships as `jniLibs/arm64-v8a/libproot.so`, the only directory the package manager extracts with the execute bit |
| The package manager extracts only names ending in `.so` | `android/app/build.gradle.kts`, the comment on `libexec-trampoline.so` | proot's DT_NEEDED names `libtalloc.so.2`, which cannot be packaged. It is unpacked into app storage and found through `LD_LIBRARY_PATH`: loading from `filesDir` is permitted where executing is not |
| Android refuses `link(2)` inside a rootfs | measured in the toolchain work | Every guest starts with `--link2symlink`, not as a preference |
| proot needs a loader, and the loader has to be executable | `PROOT_LOADER`, `_binary_loader_exe_start` in the binary | The chosen build embeds its loader in the executable, which is why it can be installed at all |
| The chosen build was linked against `libtermux-exec.so` | DT_NEEDED of the upstream asset | `LD_PRELOAD` names the library this app already builds in `scripts/build-termux-exec.sh` |
| No xz decoder on Android | platform | The installer reads `tar.gz` only. Alpine publishes it; Debian's archive has to be republished as gzip by the release pipeline |

## 3. What was rejected

* **Compiling proot from source here.** It needs libtalloc, which is not in the NDK,
  and the Android patches live in a fork whose build expects Termux's prefix. Three
  builds deep before a binary exists, and each is maintenance this project would own.
* **Running the editor inside the guest.** See section 1.
* **`targetSdk` 28.** It is what makes proot work without any of the above, and it is
  what Termux does. It also costs the Play listing and the security posture.
* **A second installer and a second first-run state machine.** The new screens call
  the same shapes as the toolchain cards, and the same anchored delete.

## 4. Reuse

| Source | License | What is reused |
|---|---|---|
| `termux/proot` | GPL-2.0 | The engine, upstream of the binary this app ships |
| `CypherpunkArmory/UserLAnd-Assets-Support` | MIT | The proot executable and libtalloc, pinned by commit and sha256 in `scripts/download-proot.sh` |
| `termux/proot-distro` | GPL-3.0 | The shape of the catalog only: a per-distro name, a URL and a digest. No code is copied, because GPL-3.0 code inside this MIT tree would change this tree's license |
| `EXALAB/AnLinux-Resources` | GPL-2.0 | Reference for the invocation; not shipped |

## 5. Risks

| Risk | Mitigation |
|---|---|
| The guest loader cannot be executed under this policy | `ProotOnDeviceTest` answers it before any screen is built, with a negative control that fails loudly |
| Google Play policy on custom executable loaders | UserLAnd ships on Play today with this exact technique. The listing is still a risk to state plainly in the release notes |
| A rootfs is hundreds of megabytes | Per-distro size on the card, pre-flight that counts archive and tree, uninstall anchored at the app's files directory |
| Removing a distro destroys the workspace inside it | Confirmation plus an export to a chosen folder before removal. `storage/SafOutboundWriter.kt` already writes to one |
| Updating an image destroys the guest's home | An explicit update path that copies the home out, re-extracts and copies it back, with a marker so an interrupted update is retried rather than half-applied |

## 6. Milestones

1. Engine: `RootfsCatalog`, `RootfsImage`, `RootfsInstaller`, `ProotLauncher`, held by the JVM suite.
2. `scripts/download-proot.sh`, and `ProotOnDeviceTest` on a real arm64 device.
3. The two screens, the manifest, and the terminal profile.
4. The release pipeline that publishes a signed manifest and a gzip Debian image.
5. Notices: `NOTICE.md`, `docs/LEGAL_NOTICES.md` and `licenses/` gain the proot entry,
   and `scripts/check-library-attribution.py` is the gate that says so.
