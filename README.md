# libmpv for Android

Based on [mpv-android](https://github.com/mpv-android/mpv-android)

## Plasma's build

This fork of [libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android) is the build of libmpv that Plasma, an Android TV launcher, uses. It differs from upstream in these ways:

- **FFmpeg** also builds the AC-3 encoder, the S/PDIF muxer and the bwdif deinterlacer (`buildscripts/scripts/ffmpeg.sh`). mpv uses them to encode surround sound to Dolby Digital (`af=lavcac3enc`), to pass Dolby and DTS through (`audio-spdif`), and to deinterlace when it decodes in software or copy-back mode.
- **mpv's Android sound output** has a patch (`buildscripts/patches/mpv`) so that E-AC-3, TrueHD and DTS-HD pass through too. They go out as IEC 61937 at 192 kHz, on 8 channels for TrueHD and DTS-HD MA. Without the patch, mpv capped them at the output's native rate in stereo and decoded them. Where Android 10 or later says the output can't take one, mpv decodes it to PCM.
- **FFmpeg's HTTP reader** has a patch (`buildscripts/patches/ffmpeg`) that adds the option `reconnect_live`. Since 9.0.3, FFmpeg takes the end of a reply without a length for the end of the stream, so a live stream that its server drops would stop there. With this option it connects again. The patch also keeps FFmpeg from reconnecting to finish an HLS or DASH manifest, which it asked for without end when a server cut one short.
- **FFmpeg is 9.0.3**, not 9.1 as upstream has it. With `reconnect` on, 9.1 keeps asking for an HLS playlist that comes without a length, and never plays it.
- **curl** is left out. With it, mpv 0.42 opens every http address through curl, and FFmpeg's reconnect options don't apply.
- **Coordinates** are `ca.gureet.plasma:libmpv`, and the version is mpv's plus `-plasma.N`, for example `0.42.0-plasma.1` (set in `gradle.properties`). The package is still `dev.jdtech.mpv`, so the API is upstream's.
- **Releases** are on this repository's [releases page](https://github.com/gureetk/plasma-libmpv/releases) as `libmpv-<version>.aar` with `SHA256SUMS`, and with `ivy-<version>.xml`, which lets Gradle fetch the AAR from there as an Ivy module. Pushing the tag `v<version>` builds and publishes one, and so does running the Publish workflow by hand on `main`, which makes the tag itself. Nothing goes to Maven Central.

## Building from source

Take a look at [README.md](buildscripts/README.md) inside the `buildscripts` directory.

The AAR bundles the following native libraries, which are built by the [buildscripts](buildscripts/README.md):

| Library | Version | License |
| ------- | ------- | ------- |
| mpv | 0.42.0 | GPL-2.0-or-later |
| FFmpeg | 9.0.3 | GPL-3.0-or-later |
| libplacebo | 7.387.0 | LGPL-2.1-or-later |
| libass | 0.17.5 | ISC |
| lua | 5.2.4 | MIT |
| mbedtls | 3.6.8 | Apache-2.0 |
| freetype | 2.15.0 | FreeType License (FTL) or GPL-2.0-or-later |
| fontconfig | 2.18.4 | fontconfig license (permissive) |
| fribidi | 1.0.18 | LGPL-2.1-or-later |
| harfbuzz | 15.2.0 | Old MIT |
| libunibreak | 8.0 | Zlib |
| dav1d | 1.5.5 | BSD-2-Clause |
| libxml2 | 2.15.4 | MIT |

`libmpv.so` and the FFmpeg libraries are bundled as shared libraries, the remaining libraries are statically linked into them. Versions are maintained in [`buildscripts/include/depinfo.sh`](buildscripts/include/depinfo.sh).

## Licensing

The source code in this repository is licensed under the [MIT license](LICENSE).

Since `libmpv.so` links against the FFmpeg libraries and other GPL-licensed components, the effective license of the binaries in the AAR is **GPL-3.0-or-later**. Apps distributing the AAR must comply with the terms of that license. See the table above for the licenses of the individual components.
