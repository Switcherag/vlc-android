# USB DVD drives (usb-dvd branch)

Plays DVDs from a USB DVD drive on Android devices that have no CD-ROM
driver (Android TVs, phones), without root.

- The app opens the drive with Android's USB API (`UsbDvd.kt`,
  `UsbDvdActivity.kt`) and plays `dvd://` with the option
  `:dvd=usbdvd:<fd>`.
- VLC's DVD stack (dvdnav, libdvdnav, libdvdread) is unchanged.
- libdvdcss gets a usbfs backend: USB mass-storage Bulk-Only Transport,
  SCSI READ(10), and the CSS commands sent over USB. Source:
  [Switcherag/libdvdcss `usb-dvd`](https://github.com/Switcherag/libdvdcss/tree/usb-dvd),
  branched from 1.4.3, the version VLC 3 builds.
- It reaches the VLC build as `buildsystem/patches/vlc/0001-contrib-dvdcss-add-USB-DVD-drive-backend.patch`,
  which `compile.sh` applies on top of libvlcjni's VLC checkout.

## Build

Linux, with the packages from the
[VideoLAN AndroidCompile guide](https://wiki.videolan.org/AndroidCompile),
the Android SDK, and two NDKs:

| ABIs | NDK |
|---|---|
| armeabi-v7a, x86 | r21 (21.4.7075529), required by libvlcjni 3.x |
| arm64-v8a, x86_64 | r27 to r29 (r28c = 28.2.13676358 works; r30 is refused) |

One ABI, development build:

```sh
ANDROID_SDK=~/Android/Sdk ANDROID_NDK=~/Android/Sdk/ndk/21.4.7075529 \
    buildsystem/compile.sh -a armeabi-v7a
```

The first build of each ABI compiles all of VLC's contribs: 30 to 60 minutes.
If a broken system `meson` makes the medialibrary step fail, put VLC's own
first: `PATH=$PWD/libvlcjni/vlc/extras/tools/build/bin:$PATH`.
Never use `compile.sh --reset` with local VLC changes.

Test APKs, one per ABI, release-mode native code, installable next to the
official VLC (package `org.videolan.vlc.debug`, signed with the local debug key):

```sh
ANDROID_SDK=~/Android/Sdk NDK_32=<r21> NDK_64=<r28c> TAG=usbdvd2 \
    buildsystem/usb-dvd-release.sh            # → ./usb-dvd-release/
gh release create 3.7.2-usbdvd2 --prerelease usb-dvd-release/*.apk
```

When only the app changed, `PACKAGE_ONLY=1` reuses the native code already
built and takes a minute.

## Changing libdvdcss

Work in the libdvdcss `usb-dvd` branch, then refresh the patch carried here
(from the vlc-android root, with libdvdcss cloned next to it):

```sh
V=libvlcjni/vlc; P=buildsystem/patches/vlc/0001-contrib-dvdcss-add-USB-DVD-drive-backend.patch
git -C $V checkout -- contrib/src/dvdcss && rm -f $V/contrib/src/dvdcss/usbdvd.patch
git -C ../libdvdcss diff 1.4.3 usb-dvd > $V/contrib/src/dvdcss/usbdvd.patch
sed -i 's|\t$(MOVE)|\t# USB DVD drives through usbfs (Android): https://github.com/Switcherag/libdvdcss\n\t$(APPLY) $(SRC)/dvdcss/usbdvd.patch\n\t$(MOVE)|; s|\t$(REQUIRE_GPL)|\t$(REQUIRE_GPL)\n\t$(RECONF)|' $V/contrib/src/dvdcss/rules.mak
git -C $V add -N contrib/src/dvdcss/usbdvd.patch
git -C $V diff -- contrib/src/dvdcss > $P
git -C $V checkout -- contrib/src/dvdcss && git -C $V reset -q contrib/src/dvdcss/usbdvd.patch && rm $V/contrib/src/dvdcss/usbdvd.patch
```

The next `compile.sh` run swaps in the new patch and rebuilds libdvdcss.

## Test

- **Desktop, no Android:** build libdvdcss (`autoreconf -fi && ./configure && make && make tools`),
  unmount the disc, give yourself access to the drive's usbfs node
  (udev rule with `TAG+="uaccess"` on its vendor/product id), then
  `DVDCSS_VERBOSE=2 test/csstest usbdvd:/dev/bus/usb/BBB/DDD <sector>`.
  The output should match `test/csstest /dev/sr0 <sector>`.
- **Device:** `adb install` the APK, plug the drive (use both USB plugs if it
  has two), accept "Open VLC?", or select **USB DVD drive** in the TV home
  Browsing row or the phone Browse tab. Once VLC has the USB permission, the
  entry is named after the disc (ISO 9660 volume name), checked at start, on
  USB plug/unplug and when the TV home comes back; never in the background.
  When opening takes more than 3 s, the player shows "Reading the DVD…". Logs: `adb logcat | grep -iE 'libdvdcss|dvdnav|UsbDvd'`.
- **Emulator:** images have no USB host service, so the app's flow cannot run
  there. A rootable `google_apis` x86_64 image with
  `-usb-passthrough vendorid=…,productid=…` still runs VLC on the drive: as root,
  `setenforce 0`, make the guest's usbfs node writable and put
  `--dvd=usbdvd:/dev/bus/usb/BBB/DDD` in Settings → Advanced → Custom libVLC options.

## Known limits

- Only drives reporting the USB mass-storage subclass 2 (CD/DVD command set)
  are detected; USB sticks report 6.
- A drive whose region does not match the disc refuses title keys: libdvdcss
  then recovers them from the disc, which can take minutes on the first play.
  Keys are cached in the app's `app_vlc/.dvdcss/`.
