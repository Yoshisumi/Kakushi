Kakushi for Android 0.9.0-alpha-r1 (34) · 2027-01-01

Android client and adaptations by 吉住あお (Yoshisumi Ao).
Kakushi is free software under the GNU General Public License, version 3.
It is distributed without warranty. See LICENSE for the complete terms.
The upstream projects retain their authorship, copyrights and license terms.

## Build inputs

FlClash 0.9.6 · FlClash contributors · GPL-3.0

https://github.com/concord-net/FlClash

dc3f620159197a3bfeb99f6d70185266d314de42

Concord · Concord contributors · GPL-3.0-or-later

https://github.com/concord-net/concord

1a5fa60285bc2a864a5cd539c55a81f13b31eba0

Preserve both projects' LICENSE files and Concord's THIRD_PARTY_NOTICES.md.

Kakusu 0.1.0-alpha-r1 · based on the above Concord revision · GPL-3.0-or-later

Source: concord-build/kakusu/kakusu-0.1.0-alpha-r1-source.tar.gz
SHA-256: 4a77f8f0ace3c1c68a864bec283214e412ae204c9416428b0ab4b2edd3ae4e8e

The Android archive omits the Windows-only Wintun DLLs and repository automation files.
The archive includes its own LICENSE and THIRD_PARTY_NOTICES.md. The Android
adaptation isolates the library name, C entry points and JNI classes, and
applies the Android DNS, TUN, selection and profile guards to staged copies.
NaiveProxy uses the Rust backend. No Chromium binary is bundled.

Kakushi 0.3.4 adds Android-only changes to the staged Concord socket and
listener code for delegated transparent sockets, strict startup checks and
dual-stack loopback listeners. The routing helper is part of Kakushi.
The latter identifies code, data, designs and behavioral references used by
Concord, including components adapted through other upstream projects.

Kakushi 0.8.2 changes the default UDP idle timeout in the staged Concord
proxy from 60 to 300 seconds to match the Android TUN default.

## Optional geographic databases

GeoSite, GeoIP and ASN databases are downloaded separately from
https://github.com/MetaCubeX/meta-rules-dat (GitHub Releases or jsDelivr).
They are not bundled with the APK or the source distribution. See the
upstream project for data sources and applicable terms.

## Configuration conversion and historical attribution

mihomo · MetaCubeX and contributors · GPL-3.0

https://github.com/MetaCubeX/mihomo

148bb6b3c8cc473abf6fc7a5b42070ea4e6e9330 (Kakushi 0.3.2 reference)

Kakushi's profile adapter continues the configuration, staging and conversion
work formerly in native/. In 0.3.2 the share-link importer called mihomo's
common/convert package, and profile handling used its configuration types and
parsers. Credit for the upstream conversion logic and the corresponding
adaptations is retained here. In 0.3.3 profile/links.go handles share links,
profile/config.go reads YAML with yaml.v3, and profile/selections.go reads
legacy selections with bbolt. The build no longer requires the mihomo checkout
or links the mihomo module. Concord is the sole proxy engine.

## Android references

Clash Meta for Android 2.11.38 · MetaCubeX and contributors · GPL-3.0

https://github.com/MetaCubeX/ClashMetaForAndroid

7d82b6ca8f35d16db7b19dcf5d6aded4e5f89088

Reference for Android integration and profile, routing and automation features.
The navigation and Nothing appearance settings also draw on uTashiori Android.

Google Material Symbols Rounded · Google · Apache License 2.0

https://github.com/google/material-design-icons/tree/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/symbols/android

The home, lan and devices symbols (24px, outlined and fill1) are used in the
bottom navigation. The Android XML tint was removed for Compose tinting.
The Apache License 2.0 text is bundled in docs/dependency-notices.json,
entry 4b6062c11fef70a520223b3c3c6591e6b00fa09fdc6fb0f35e486b41e78fe11f.

## Changes in Kakushi

Kakushi uses a native Kotlin/Jetpack Compose client and its own launcher
artwork. It builds Concord and Kakusu, their shared Go tsnet helper, an adapted FlClash Android
JNI bridge and a separate offline Go profile adapter from source. The Flutter
client and Prism UI are not linked.

The concord-build/ scripts adapt group selection, rule publication, usage
reporting, dashboard statistics, system DNS, dns.fake-ip-disable-mapping and
Android x86 support. They expose an offline Android profile check through
libconcord.so or libkakusu.so without loading the session JNI runtime. They also change the
FlClash JNI package, check platform callbacks before engine startup
and use the Kakushi name. The Android resolver bridge in native/ provides
network-specific system DNS on Android 9 and later. Socket-pair fixtures in
tools/ are for Linux tests only.

## Corresponding source and dependency licenses

See README.md and concord-build/README.md for build and installation steps.
Use tools/sources.py to restore and verify the three pinned build inputs from
the matching source distribution. Patches are applied to generated copies.
The FlClash snapshot includes Android JNI sources, licensing and required
metadata. The Windows EnableLoopback executable and Concord's Windows Wintun
DLLs are excluded.

The dependency list under Settings → About → Open-source licenses and notices
provides bundled license texts. The source catalog in docs/dependency-notices.json
includes supplemental sources and SHA-256 references. Concord's tsnet helper
uses separate Go modules maintained by MetaCubeX, including its Tailscale fork.
Retain their notices and the notices for the profile adapter's dependencies.
Preserve this file, upstream licenses, third-party notices and corresponding
source when redistributing the application.

## Unicode emoji data

The group name display uses merged code point ranges derived from
https://www.unicode.org/Public/18.0.0/ucd/emoji/emoji-data.txt.

UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2026 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.
