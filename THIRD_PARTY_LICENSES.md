# Third-party software

Bundled by `java Build.java build` and `package`:

| Component | Version | Licence | Notes |
|---|---|---|---|
| Gson | 2.10.1 | Apache-2.0 | |
| SQLite JDBC (Xerial) | 3.44.1.0 | Apache-2.0 | Includes SQLite (public domain). Newer releases exist |
| SLF4J API and NOP | 1.7.36 | MIT | Required by SQLite JDBC |
| Go runtime and standard library (inside each worker binary) | build machine's Go | BSD-3-Clause | Include its notice when distributing |
| Java runtime and JavaFX (packaged builds) | Liberica Full | GPL-2.0 with Classpath Exception, plus the notices inside the runtime | Keep the runtime's `legal/` folder in packages |
| Inno Setup (build tool for the Windows installer) | Inno Setup | Inno Setup License (free, including commercial use) | Not distributed; the setup program it creates contains its small stub |

Archive Manager (Java worker), in `modules/archive-manager/lib/`:

| Component | Version in `lib/worker` now | Version `Build.java deps` fetches | Licence |
|---|---|---|---|
| Apache Commons Compress | 1.25.0 (Ubuntu package) | 1.27.1 | Apache-2.0 |
| Apache Commons IO | 2.11.0 | 2.16.1 | Apache-2.0 |
| Apache Commons Lang | 3.14.0 | 3.14.0 | Apache-2.0 |
| Apache Commons Codec | 1.16.0 | 1.17.1 | Apache-2.0 |
| XZ for Java | 1.9 | 1.10 | 0BSD / public domain |

**Known issue.** Commons Compress before 1.26 has CVE-2024-25710 (endless loop reading a damaged DUMP archive) and CVE-2024-26308 (memory exhaustion reading a crafted Pack200 archive). Archive Manager chooses the reader from the file extension (zip, tar, tar.gz, tar.bz2, tar.xz, 7z only) and never auto-detects a format, so neither reader can be reached through it. Still, replace the jars before a release: run `java Build.java deps`, which removes the older copies and fetches the versions in the right-hand column. Those versions were chosen from memory of Maven Central and have not been downloaded or tested here.

Test only, not shipped: JUnit Platform Console Standalone (EPL-2.0).

This table is from upstream project knowledge. Check each jar's own notices, and include the full licence texts, before a public release. The in-app **Open Source Licenses** button opens this file in the project repository, so keep it committed there.
