# Fabric 26.3 port: what is left

Build: `cd fabric; JAVA_HOME=<jdk-25>; ./gradlew --no-daemon build` → `build/libs/PrismaAC-fabric-<version>.jar`.
The mod compiles the core from `../src/main/java` (patterns in `build.gradle`); Fabric-only code is in
`src/main/java/dev/prisma/ac/fabric`. Core files must not import Bukkit (use `dev.prisma.ac.platform`).
PacketEvents is GPL-3.0: it is NOT bundled, the server installs the `packetevents` Fabric mod.

## Done (compiles; never run on a live server)
- Platform layer, config, join/quit, per-tick world sampling (FabricSampler), alerts, punishments, commands.
- Staff tool commands with the Bukkit text (`log/ToolText`): `/prisma logs`, `stats` (text, no menu), `exempt`,
  `physics`, `esp` (anti-ESP diagnostics).
- FabricEvents: hits (multiaction, mace, reach, hand-noclip, hitbox), damage, block break, right/left click,
  item use (fireworks), autorespawn, respawn/world change → mitigation reset, air place, autoanchor and
  autocrystal clicks, pistons.
- Mixins (`dev.prisma.ac.fabric.mixin`, `prismaac.mixins.json`): block placement (BlockItem.place), teleports,
  inventory clicks and hand swaps (mitigation), totem pop and the autototem test's protection, crystal
  placement, pistons, block updates (anti-xray), the entity tracker (entity hiding).
- Anti-ESP: anti-xray (shared `esp/AntiXrayCore`, Fabric side `FabricAntiXray`, deepslate floor included),
  fake health/equipment (`FakeStatsFilter`), entity hiding behind walls (`FabricVisibility` through the
  server's tracker: the TAB list is never touched). Keepalive/mount packets (`ExtraPacketListener`) and the
  mount sampler (`FabricMounts`).
- Locator bar: the server's waypoint decision leaves out vanished staff and players hidden by the
  anti-ESP (`ServerWaypointManagerMixin`, as Paper's `canSee`), a net on the connection's `send` drops what still
  goes out for them (`ConnectionMixin`), and a hidden player is only a direction, as on Paper (`FabricWaypoints`,
  `esp/LocatorBarDirection`).

## To do
1. Live test on a Fabric 26.3 server with the packetevents mod: the mod loads (every mixin applies), join,
   hits, placements, anti-xray (ores hidden, revealed when mined), players hidden behind walls, physics flags.
2. The anti-xray GUI is Bukkit-only.
3. GUI and staff tools that are still Bukkit-only: watchlist, reports, recorder commands, the punish menu (on Fabric
   `/pban <player>` lists the reasons in chat), vanish no-pickup, no-mob-target, pressure plates, server list.
4. Anti-xray world names on Fabric are dimension paths (`overworld`, `the_nether`, `the_end`) for
   `antiEsp.blocks.worlds` / `disabledWorlds`; scaffolding placements extended upward are judged at the
   clicked position.
5. Zones (`ZoneService`) are Bukkit-only: `edgetiming` judges parkour only in combat (`parkourCombatOnly`) on both
   platforms instead of excluding parkour zones.
6. `autofish` gets its fishing events from Bukkit's `PlayerFishEvent` (`WorldListener.onFish`): on Fabric nothing
   calls `AutoFishCheck.onBite` and the check never judges. It needs a mixin on the fishing hook's bite (send the
   marked PING there, as `onFish` does on BITE) and on its lure, miss, reel-in and end.

## Rules
- Grim (GPL) = ideas only, never copy code; decompiled Mojang code is read, never pasted.
- Code comments in English, player-visible strings `Lang.t(it, en)`; config/lang texts neutral, CRLF.
- IPs never in clear text.
- Brand spoofing: alert only, never an automatic ban.
