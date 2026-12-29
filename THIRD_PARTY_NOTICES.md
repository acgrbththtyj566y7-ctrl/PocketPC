# Third-party engine notices

PocketPC's planned x86 virtual-machine engine is based on the Android port in
[Limbo Emulator](https://github.com/limboemu/limbo), which incorporates QEMU.

- Limbo Emulator: GNU General Public License, version 2 (GPL-2.0).
- QEMU: GNU General Public License, version 2 (GPL-2.0), with component-specific
  notices where applicable.
- GLib, libffi, Pixman, and SDL are separately licensed projects. Their license
  texts are retained in their upstream source checkouts during the build.
- The native build script pins upstream release tags and applies the Android
  patches maintained by Limbo.

The generated native artifact includes Limbo's COPYING file. Before distributing
an APK containing these libraries, PocketPC must also provide the complete
corresponding source for every included component, the applied patches, build
scripts, and applicable license notices as required by each license.

This notice is not a substitute for reviewing every bundled component's license.
