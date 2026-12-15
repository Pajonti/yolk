# Third-Party Notices

Yolk itself is licensed under the **Apache License, Version 2.0** (see [LICENSE](LICENSE)).

Yolk's Java backend JAR and Vue.js frontend bundle link exclusively against permissively licensed open-source dependencies (Apache-2.0, MIT, BSD, ISC, EPL-2.0/EDL-1.0, Bouncy Castle License).

## Standalone External CLI Tools Bundled in the Docker Image

The all-in-one Yolk Docker image bundles independent command-line utilities invoked strictly as separate OS subprocesses (`ProcessBuilder`). Each tool remains governed by its own upstream license:

| Tool | Purpose | Upstream Project | License |
| --- | --- | --- | --- |
| **Calibre CLI** (`ebook-convert`, `ebook-polish`) | Universal ebook format conversion (33 formats) and EPUB2→EPUB3 / AZW3 polishing | [kovidgoyal/calibre](https://github.com/kovidgoyal/calibre) | GNU GPL-3.0 |
| **FFmpeg & FFprobe** | Audio probing, HLS streaming remux/transcoding, M4B merging, metadata embedding | [ffmpeg.org](https://ffmpeg.org/) | GNU LGPL-2.1+ / GPL-2.0+ (distribution package) |
| **Kepubify** | Fast EPUB to Kobo KEPUB conversion | [pgaskin/kepubify](https://github.com/pgaskin/kepubify) | MIT |
| **libarchive** (`bsdtar`) | Comic archive inspection/extraction (CBZ/CBR/CB7/CBT) | [libarchive.org](https://www.libarchive.org/) | BSD-2-Clause |
| **7-Zip** (`7zz`) | Archive support (CB7/CBR/CBZ) | [7-zip.org](https://www.7-zip.org/) | GNU LGPL-2.1+ / BSD-3-Clause |
| **Eclipse Temurin JRE 25** | Java 25 Runtime Environment | [adoptium.net](https://adoptium.net/) | GPL-2.0 with Classpath Exception |
| **gosu** | Non-root privilege drop (`PUID`/`PGID`) in container entrypoint | [tianon/gosu](https://github.com/tianon/gosu) | Apache-2.0 |

Source code offers and exact package versions for distribution-provided binaries in the container image follow the Debian/Ubuntu upstream source repositories from which they are installed.
