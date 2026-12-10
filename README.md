# PrismaAC

An anticheat for Paper and Spigot, with an experimental Fabric port. It replays the vanilla client's physics tick by tick, reads aim at the level of mouse sensitivity steps and checks hits against what each client could see. Almost every check only alerts out of the box: nothing bans anyone until you decide it should.

<a href="https://youtu.be/BGJ5BAHOPZs"><img src="https://img.youtube.com/vi/BGJ5BAHOPZs/maxresdefault.jpg" alt="PrismaAC demo video: a legit player, then Speed, Fly, Blink, KillAura, X-Ray and ESP" width="640"></a>

[Demo video](https://youtu.be/BGJ5BAHOPZs) (2 min): a legit player, then Speed, Fly, Blink, KillAura, X-Ray and ESP. The demo server used stricter settings than the defaults.

- **Minecraft:** 1.21.11 and 26.1 – 26.3, from one jar
- **Server:** Paper or Spigot 1.21.11, Paper 26.x; Fabric 26.3 (experimental)
- **Download:** [releases](../../releases)
- **License:** [Apache 2.0](LICENSE)

## Features

- **81 checks** across aim, combat, movement, world and packets. Each one is explained in `config.yml` and in the in-game menu.
- **Exact movement engine:** the client's movement code for each protocol, with fluids, vehicles, slime and webs included.
- **Aim analysis:** a mouse sensitivity resolver, statistical checks and MX's neural network.
- **Hit validation:** reach and hitbox are checked against what the client saw.
- **Anti-ESP and anti-xray:** hidden players, mobs and ores are never sent to the client.
- **Mitigation:** a flag can cancel hits or set the player back instead of banning.
- **Staff tools:** a settings menu, alerts with votes, a punishment ladder with a dry run, ban and kick menus, freeze, vanish, staff chat, banwaves, reports and an alt finder.
- **Languages:** English, or Italian with `gui.language: it`.

## Installation

1. Put `PrismaAC-<version>.jar` in `plugins/` and start the server. It needs PacketEvents 2.12.1 or newer (2.14.0 for 26.3). If PacketEvents is missing, PrismaAC downloads it, checks its SHA-256 fingerprint and asks for one restart.
2. Join as an operator and run `/prisma settings`.

To update, put the new jar in `plugins/update/` and restart. Never replace the jar while the server is running.

**Fabric 26.3:** use `PrismaAC-fabric-<version>.jar` with the `packetevents` Fabric mod 2.14.0. It has not run on a live server yet, so try it on a test server first. What is left is in [fabric/TODO-FABRIC.md](fabric/TODO-FABRIC.md).

## Going live safely

Out of the box punishments are off (`punish.enabled: false`). When you turn them on, `dryRun: true` only writes to `punishments.log`.

1. Watch the alerts for a few days. Vote `[V]` (right) or `[F]` (false flag); `/prisma tuning` then shows each check's precision.
2. Turn on `punish.enabled` and keep `dryRun` on. Read `punishments.log`.
3. Turn `dryRun` off once no honest player shows up there for a week. Then mark more checks `punishable: 1`, one at a time.

## Commands

`/prisma` (also `/pac`, `/ac`; permission `prisma.admin`): `settings`, `alerts`, `info`, `logs`, `tuning`, `exempt`, `replay`, `record`, `reload`. Tab completion lists the rest.

Staff commands: `/pban`, `/pkick`, `/pfreeze`, `/pvanish`, `/psc`, `/banwave`, `/sus` and `/report`. The short names (`/ban`, `/kick`, `/vanish`...) are registered only when no other plugin uses them.

## API

```java
PrismaAPI.exempt(player, "movement", 3000); // 3 s without movement checks
```

`dev.prisma.ac.api.PrismaAPI` also has `unexempt`, `isExempt` and `getViolationLevel`, and `PrismaFlagEvent` can be cancelled. Add `softdepend: [PrismaAC]` to your `plugin.yml`.

## Building

JDK 21 or newer: `./gradlew build` writes `build/libs/PrismaAC-<version>.jar`. The test benches in `src/banco/` run without a server: `./gradlew tasks --group verification` lists them.

## Reporting false flags and bypasses

- **False flags and bugs:** open an [issue](../../issues/new/choose).
- **Bypasses, crashes and exploits:** do not open a public issue. Report them privately as described in [SECURITY.md](SECURITY.md).
- **Code:** see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache License 2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE). Credits are in [THIRD-PARTY.md](THIRD-PARTY.md). PacketEvents (GPL-3.0) is a separate plugin and is not bundled. MX's network weights are in the public domain. PrismaAC is not affiliated with Mojang, Microsoft or PaperMC.
