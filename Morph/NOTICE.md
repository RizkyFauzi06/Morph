# Third-Party Software Notices and Licenses

Morph incorporates third-party open-source libraries. Their respective copyright notices and licenses are listed below:

## 1. FFmpegKit (Full Package)
- **Version:** 8.1.7
- **License:** GNU General Public License v3.0 (GPL-3.0) / LGPL-3.0
- **Source:** https://github.com/arthenica/ffmpeg-kit

## 2. AndroidSVG
- **Version:** 1.4
- **Copyright:** Copyright 2013-2019 Paul LeBeau, Cave Rock Software Ltd.
- **License:** Apache License 2.0
- **Source:** https://github.com/BigBadaboom/androidsvg

## 3. Kotlin, Kotlin Coroutines, & Android Jetpack (Compose / AndroidX)
- **Copyright:** Copyright JetBrains s.r.o. and The Android Open Source Project
- **License:** Apache License 2.0

## 4. x264
- **Version:** build 165 (8-bit, compiled into `libmorph-native.so` for arm64-v8a)
- **Copyright:** Copyright (C) 2003-2025 x264 project (VideoLAN)
- **License:** GNU General Public License v2.0 or later (compatible with Morph's GPL-3.0)
- **Source:** https://code.videolan.org/videolan/x264 (placed in `app/src/main/cpp/third_party/x264` when building)

## 5. PDFium
- **Version:** chromium/8206, prebuilt without V8 and XFA by [pdfium-binaries](https://github.com/bblanchon/pdfium-binaries) (`libpdfium.so` for arm64-v8a and x86_64)
- **Copyright:** Copyright 2014 The PDFium Authors
- **License:** BSD 3-Clause and Apache License 2.0. The full texts, including those of the libraries built into PDFium (FreeType, ICU, libjpeg-turbo, OpenJPEG, Little CMS, zlib and others), are in `app/src/main/cpp/pdfium/licenses/`
- **Source:** https://pdfium.googlesource.com/pdfium/

---

### Apache License, Version 2.0 (Summary Notice)
Licensed under the Apache License, Version 2.0 (the "License"); you may not use these files except in compliance with the License. You may obtain a copy of the License at:

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.