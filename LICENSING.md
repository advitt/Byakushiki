# Byakushiki licensing

SPDX-License-Identifier: GPL-3.0-only

Copyright (C) 2026 advitt, for the original Byakushiki contributions.
Other authors retain their rights in the components identified below.

Byakushiki is a modified distribution based on UnionClef. You may redistribute
and modify the combined mod under version 3 of the GNU General Public License,
as published by the Free Software Foundation. See [LICENSE](LICENSE).
This program is provided without warranty, including any implied warranty of
merchantability or fitness for a particular purpose. Individual components
retain their own notices and any additional permissions described below.

## Changes by advitt

- 2026-11-28. Ported selected UnionClef code to Fabric for Minecraft 1.21.1.
  Adapted the AltoClef tasks, settings and Tungsten pathfinding for a
  server-controlled fake player. Added the Byakushiki integration.
- 2026-12-12. Changed companion movement, path following, swimming, passage
  handling, item delivery and attention. Separated the base from the Rinko add-on.
- 2026-12-20. Updated movement and look handling for Byakushiki 0.2.5.
- 2026-12-27. Prepared this source distribution from the 0.2.5 development
  revision `8c09b84744fb226dd8e61fdacc6b740f54c81d7b`. Corrected the Fabric
  license field, added distribution notices and build checks. Renamed the
  mod ID, Java packages, entry points, debug channel and artifact to Byakushiki.
- 2026-12-30. Updated sneak greeting detection, timing and tests for 0.2.6.

The source tree, including the Gradle scripts and wrapper, is the preferred
form for making changes. When offering binaries for download, offer the
matching source tree with these files and notices alongside the binary.
The original development revision alone omits the release packaging changes.

## Upstream code

### UnionClef

The code under `src/main/java/adris/altoclef` and
`src/main/java/kaptainwutax/tungsten` includes code adapted from
[UnionClef](https://github.com/3ndetz/unionclef). The upstream author list
credits TacoTechnica, James Green, Marvion Kirito, MiranCZ and 3ndetz.

The [upstream README](https://github.com/3ndetz/unionclef/blob/4570580bc53eb440881c2dc660bf7074ef623a22/README.md#license)
identifies GPL-3.0 and refers to the [GNU GPL version 3](https://github.com/3ndetz/unionclef/blob/4570580bc53eb440881c2dc660bf7074ef623a22/LICENSE).
The upstream Fabric descriptor also contains an MIT label. This distribution
uses the GPLv3 terms for the combined work. The linked revision is a reference
for the notices and fork history. The precise starting commit of the port is
unconfirmed.

### AltoClef

Copyright (c) 2020 Adris Jautakas. See the complete
[MIT permission and warranty notice](LICENSES/MIT-AltoClef.txt).
The lineage includes [AltoClef](https://github.com/gaucho-matrero/altoclef),
the [MarvionKirito](https://github.com/MarvionKirito/altoclef) and
[MiranCZ](https://github.com/MiranCZ/altoclef) forks, and
[AutoClef](https://github.com/3ndetz/autoclef).

### Baritone and Shredder

Parts of the settings, goals, movement and pathfinding code derive from
[Baritone](https://github.com/cabaletta/baritone) by leijurv, Brady and
contributors, via the AltoClef, Shredder and UnionClef projects.
`adris/altoclef/settings/AltoClefSettings.java` retains its upstream
LGPL-3.0-or-later header. The source comments identify other ports,
including movement rules in `BlockPathWalker.java`. See the
[GNU Lesser General Public License version 3](LICENSES/LGPL-3.0.txt)
and the accompanying [GPL version 3](LICENSE).

### Tungsten

The pathfinding code comes through [Tungsten](https://github.com/KaptainWutax/Tungsten)
and the [Hackerokuz](https://github.com/Hackerokuz/Tungsten) and
[3ndetz](https://github.com/3ndetz/Tungsten) forks. The UnionClef README
and the Tungsten Fabric descriptor identify CC0-1.0. The upstream
[Tungsten repository license](https://github.com/3ndetz/Tungsten/blob/HEAD/LICENSE)
contains GPLv3. Both the [CC0 text](LICENSES/CC0-1.0.txt) and the
[GPLv3 text](LICENSE) are included. No blanket CC0 dedication is made
for Byakushiki or for the changes to the pathfinder.

## Libraries and build tools

- The nested [Jackson](https://github.com/FasterXML/jackson) annotations, core
  and databind JARs are distributed under the [Apache License 2.0](LICENSES/Apache-2.0.txt).
  The original LICENSE, NOTICE and additional third-party notices, including
  FastDoubleParser and fast_float notices in jackson-core, are in the
  META-INF directories of the respective nested JARs under `META-INF/jars`.
- The Gradle Wrapper is distributed under Apache-2.0. Its distribution
  [license](gradle/wrapper/GRADLE-LICENSE.txt) and
  [notices](gradle/wrapper/GRADLE-NOTICE.txt) accompany the source tree.
- Minecraft, Fabric Loader and Fabric API are installed separately. Their
  respective terms apply. This license grants no rights to Minecraft assets.
