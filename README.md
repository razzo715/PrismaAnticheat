# PrismaAC

A modular anticheat for Paper and Spigot servers, with an experimental Fabric port. PrismaAC replays the vanilla client's physics tick by tick to judge movement. It reads aim at the level of mouse sensitivity steps, and it rebuilds what each client can see to check combat. The design aims to stay quiet on honest players: almost every check alerts out of the box, but nothing bans anyone until you decide it should.

- **Minecraft:** 1.21.11 and 26.1 – 26.3, from one jar
- **Server:** Paper or Spigot 1.21.11, Paper 26.x; Fabric 26.3 [(experimental)](#fabric-experimental)
- **Download:** the [releases](../../releases) page
- **License:** [Apache License 2.0](LICENSE)

---

## Features

- **81 checks**, all enabled by default, across aim, combat, movement, world and packets (see the [list](#checks)).
- **Exact movement engine.** The client's own movement code is rewritten per protocol: 1.21.11, 26.1, 26.2 and 26.3. It covers fluids, ladders, webs, honey, slime and bouncy blocks, vehicles and blocks the client predicts before the server confirms them. Ticks it cannot model exactly fall back to a tolerant prediction engine instead of being guessed.
- **Aim analysis.**
  - A resolver finds the player's mouse sensitivity, so rotations that are not whole sensitivity steps stand out.
  - Statistical checks cover snaps, smoothing, rounding, patterns and target lock.
  - A recurrent neural network scores aim; its weights are public domain, from MX.
- **Hit validation.** Reach and hitbox are checked against a replica of what the client saw: positions sent by the server, transaction timing and client-side interpolation.
- **Anti-ESP and anti-xray.** ESP cannot be detected, so PrismaAC removes the data it needs. Players, mobs and items the client cannot see are not sent. Neither are hidden ores, nor enemy health and armor. Vision is simulated block by block, with safeguards so that honest players never see opponents pop out of nowhere.
- **Mitigation before punishment.** A flag can trigger a correction instead of a ban: a setback, a dismount, cancelled hits, clicks or block actions, or fall damage applied. An innocent player loses a few hits; a cheater loses the advantage.
- **Staff tools.**
  - An in-game settings menu (`/prisma settings`) edits everything; each change is saved and applied at once.
  - Alerts can be grouped and come with click buttons.
  - The punishment ladder has a dry run.
  - Staff commands: ban/kick menus, freeze, vanish, staff chat and banwaves.
  - Player tracking: the sus list, a watchlist, player reports and an alt finder.
  - Integrations: a Discord webhook, flag history and replays saved as evidence.
  - Alert votes (`[V]`/`[F]`) measure each check's precision on your server.
- **Client information.** Brand and channel inspection, plus a sign-based mod check. These only warn staff and never ban automatically.
- **Exemptions.** Worlds and WorldGuard regions can turn checks off, and other plugins can exempt players through [an API](#api-for-other-plugins).
- **Languages.** English by default; Italian with `gui.language: it`.

## Requirements

| | |
|---|---|
| Server | Paper or Spigot **1.21.11**, or Paper **26.1 – 26.3** (tested on 26.3) |
| Java | whatever your server needs (Java 21 for 1.21.11, Java 25 for 26.x) |
| PacketEvents | **2.12.1 or newer** (2.14.0 for 26.3). Installed automatically if missing, see below |
| Optional | WorldGuard 7 (check-free regions), Floodgate (Bedrock players) |

## Installation

1. Put `PrismaAC-<version>.jar` (from the [releases](../../releases), or built with `./gradlew jar`) in your server's `plugins/` folder.
2. Start the server.
   - If PacketEvents is missing, PrismaAC downloads `packetevents-spigot-2.14.0.jar` from the official GitHub release into `plugins/`. It checks the file's SHA-256 fingerprint, then asks for one restart.
   - To install PacketEvents yourself, set `packetevents.autoInstall: false`.
3. Join as an operator and run `/prisma settings`.

> Never replace the plugin jar while the server is running: drop the new jar into `plugins/update/` and restart.

## Fabric (experimental)

The `fabric/` folder holds the same anticheat as a server-side Fabric mod for Minecraft 26.3 (Fabric Loader 0.19.5 and Fabric API). It compiles the plugin's checks and passes CI, but it has not run on a live server yet: try it on a test server first.

- Take `PrismaAC-fabric-<version>.jar` from the [releases](../../releases), or build it with Java 25: `cd fabric && ./gradlew build` (the jar is in `fabric/build/libs/`).
- Install the `packetevents` Fabric mod (2.14.0) next to it. PacketEvents is GPL-3.0, so PrismaAC never bundles it.
- What works and what is left: [fabric/TODO-FABRIC.md](fabric/TODO-FABRIC.md).

## Safe defaults, and how to go live

Out of the box PrismaAC **watches and alerts, but does not ban**:

- `punish.enabled: false`, and when you turn it on, `dryRun: true` only writes what *would* have happened to `punishments.log`;
- the punishment score only counts checks marked `punishable: 1`: by default the deterministic ones (`badpackets`, `invalid`, `keepsprint`), where a false positive is practically impossible;
- mitigation is on, but `hitCancelMs` is 0 on checks that still need calibration on real players.

A sensible rollout:

1. Leave everything as it is and watch the alerts for a few days. Vote `[V]` (right) or `[F]` (false positive) on the alerts you can judge; `/prisma tuning` then shows each check's precision and which thresholds to raise.
2. Turn on `punish.enabled: true` while keeping `dryRun: true`. Read `punishments.log`.
3. When no player you know shows up there for a week, turn `dryRun` off.
4. Mark more checks `punishable: 1` **one at a time**, with a few days of dry run after each.

The default ladder: an alert at 10 VL, a kick at 25, a 24-hour ban at 50 and a permanent ban at 100. Bans go through your moderation plugin (`command:`) or the built-in Bukkit ban list (`builtInBan: true`).

## Configuration

| File | What it holds |
|---|---|
| `config.yml` | checks, thresholds, alerts, mitigation, punishment ladder, anti-ESP, staff features. Every option is commented, and the in-game menu shows the same comments |
| `punishments.yml` | the staff punishment reasons used by `/punish` (durations, repeat offences, icons) |
| `lang/` | plugin messages (`en`, `it`) |

- **Language:** `gui.language: en` or `it`, also switchable from the main menu. Ban, kick and alert texts you write in the config are yours, in any language.
- **Upgrades:** on startup an old `config.yml` is backed up as `config-backup-vN.yml`. New sections are added, and factory values that caused false positives are fixed, but only where you had not changed them. Data files with the Italian names of older builds (`punizioni.yml`, `storico.yml`, `sorvegliati.yml`, `canali.log`...) get their English names at the first start; a YAML file whose keys change keeps the old one as `<file>.old`.
- **Check-free zones:** `zones.worlds` and `zones.regions` (WorldGuard) take check names, categories (`movement`, `combat`, `aim`, `world`, `inventory`, `packet`...) or `"*"`. The anti-crash packet limiter always stays on.
- **Disabling a check:** set `enabled: false` in its section. A check missing from an old config still runs with factory values; the log lists those checks at startup.

## Commands

### `/prisma` (aliases `/pac`, `/ac`, permission `prisma.admin`)

| Command | What it does |
|---|---|
| `/prisma settings` | every setting in one menu |
| `/prisma alerts` | turn alerts on or off |
| `/prisma alerts mute\|focus <player>` | mute a player's alerts, or follow only one player |
| `/prisma info <player>` | sensitivity, VL, buffers, client, status |
| `/prisma debug <player>` | watch the buffers in real time |
| `/prisma logs <player> [check]` | flag history, offline players too |
| `/prisma stats` | how many players each check flags |
| `/prisma confirm\|fp <player> <check>` | mark an alert as right / a false positive |
| `/prisma tuning [check]` | precision from the votes, and thresholds to raise |
| `/prisma exempt <player> <check\|*> <seconds>` | timed exemption |
| `/prisma replay <player>` | save the last seconds as evidence |
| `/prisma audit [staff\|player\|action]` | who in the staff did what: bans, appointments, exemptions, settings changes (`staff-actions.log`) |
| `/prisma record <player> <legit\|cheat\|off>` | record a CSV trace to calibrate the aim checks (`records/<label>_<anonymous id>_<date>.csv`: no player name, the staff log says whose it is) |
| `/prisma watch <player> [reason]` · `unwatch` · `watchlist` | watched players: notice on join, recording, test bot |
| `/prisma alts <player>` | accounts seen from the same address |
| `/prisma esp <player>` | what the anti-ESP decides for nearby entities |
| `/prisma physics <player>` | the exact engine: judged ticks, offsets, reasons for skipping |
| `/prisma channels [player\|reset]` | client brands and channels |
| `/prisma modcheck <player>` | rerun the client mod check |
| `/prisma test <player> <autototem\|knockback\|bot\|lure>` | active tests (`lure`: an invisible decoy in front of the crosshair that only an aimbot or aim assist follows) |
| `/prisma reload` | reload the configuration |

The Italian names of the subcommands (`fisica`, `canali`, `vero`, `taratura`, `storico`, `esenta`, `registro`...) still work, and tab completion follows `gui.language`.

### Staff commands

PrismaAC registers its own names. The usual shortcuts (`/ban`, `/punish`, `/unban`, `/kick`, `/freeze`, `/ss`, `/vanish`, `/sc`, `/staffchat`, `/report`) are added only if no other plugin already uses them, so there are no clashes with EssentialsX, LiteBans or AdvancedBan.

| Command | What it does |
|---|---|
| `/pban <player> [duration\|reason]` | ban; without a reason it opens the reasons menu |
| `/punban <player>` · `/pkick <player> [reason]` | unban · kick |
| `/pfreeze <player>` | freeze a player for an inspection |
| `/psc [message]` | staff chat (alone: toggle) |
| `/pvanish [player\|list]` | vanish, also from the tab list |
| `/banwave [list\|add\|remove\|start\|clear]` | queue bans and send them out together |
| `/sus [list\|tp\|info\|back\|clear]` | who is most likely cheating |
| `/bot check\|stop <player>` · `/bot list` | invisible bot above a player's head: only a killaura hits it |
| `/report <player> [reason]` | report a player to the staff. If another plugin owns `/report`, PrismaAC reads its reports instead; `/segnala` always works |

### Permissions

| Permission | Default | |
|---|---|---|
| `prisma.admin` | op | all PrismaAC commands and the settings menu (includes the staff permissions below) |
| `prisma.admin.console` | op | write console commands from the menu (ladder, external ban commands). **Not** included in `prisma.admin` |
| `prisma.punish` · `prisma.ban` · `prisma.unban` · `prisma.kick` | op | punishments |
| `prisma.freeze` · `prisma.staffchat` · `prisma.banwave` · `prisma.sus` · `prisma.test` | op | staff tools |
| `prisma.vanish` · `prisma.vanish.others` · `prisma.vanish.see` | op | vanish |
| `prisma.report` | everyone | `/report`, `/segnala` |
| `prisma.immune` | nobody | cannot be punished |
| `prisma.bypass` | nobody | ignored by every check |
| `prisma.esp.bypass` · `prisma.xray.bypass` | nobody | sees everything (no anti-ESP / anti-xray) |

## Checks

| Category | Checks |
|---|---|
| Aim | `quantization` `pattern` `snap` `smoothing` `invalid` `multirotation` `rounding` `factor` `perfect` `model` `heuristic` `target` `rnn` `derp` `hugeturn` `fixedrange` |
| Combat | `reach` `hitbox` `killaura` `silentaura` `switchaura` `reaction` `lockpoint` `stillsnap` `lure` `hitflick` `multiaction` `triggerbot` `aurabot` `backtrack` `criticals` `autoclicker` `velocity` `keepsprint` `superknockback` `jumpreset` `smartcrit` `mace` `autocrystal` `autoanchor` `autototem` `autoarmor` `handnoclip` `vehicleonehit` `inventory` |
| Movement | `simulation` `physics` `prediction` `fly` `speed` `noslow` `jesus` `noweb` `fastclimb` `fastfall` `step` `highjump` `longjump` `lowhop` `strafe` `elytra` `sprint` `nofall` `noclip` `timer` `boatfly` `boatphysics` `horsephysics` `pigphysics` `striderphysics` `riptidephysics` `nosaddle` `mountspeed` `anticactus` |
| World | `scaffold` `godbridge` `airplace` `breaking` `abortbreaking` `nuker` `baritone` |
| Packets | `badpackets` `packetlimit` `fastuse` `blink` `fakelag` `pingspoof` `autorespawn` `modcheck` |

Each check's section in `config.yml`, and its page in `/prisma settings`, explains what it looks for and what each number changes.

## API for other plugins

For jump pads, grappling hooks and minigames that move players in ways vanilla does not:

```java
// plugin.yml: softdepend: [PrismaAC]
if (Bukkit.getPluginManager().isPluginEnabled("PrismaAC")) {
    PrismaAPI.exempt(player, "movement", 3000); // 3 s without movement checks
    PrismaAPI.exempt(player, "reach", 500);     // a single check
    PrismaAPI.exempt(player, 1000);             // all checks
}
```

`dev.prisma.ac.api.PrismaAPI` also offers `unexempt`, `isExempt`, `getViolationLevel` and `getCheckNames`. To cancel a single flag, listen to the cancellable `PrismaFlagEvent`. All methods can be called from any thread.

## Building

You need **JDK 21 or newer**; the Gradle wrapper downloads itself.

```bash
./gradlew build
```

The jar is written to `build/libs/PrismaAC-<version>.jar`. It is built against the oldest supported API (Paper 1.21.11, PacketEvents 2.12.1) and also runs on 26.x. Paper and PacketEvents are `compileOnly`: the server provides them.

### Test benches

`src/banco/` holds a simulated vanilla client, a network with jitter and lag spikes, and simulated cheats. It runs without a server and is not included in the jar. Run it after every change to the engine or a check:

```bash
./gradlew banco          # legit and cheat movement scenarios
./gradlew bancoFisica    # exact engine: honest clients vs. cheats just under the limits
./gradlew bancoUnita     # targeted tests (scaffold, breaking, inventory, badpackets...)
./gradlew bancoSpigot    # every class loads without Paper's classes, as on Spigot
```

Benches for specific areas run the same way, for example `bancoAura`, `bancoScaffold`, `bancoVelocity`, `bancoReach`, `bancoEsp` or `bancoXray`. `./gradlew tasks --group verification` lists them all.

- **26.x client:** add `-Dbench.v26=true` to the bench JVM to run a 26.3 client with the 26.2+ physics.
- **26.x API check:** `./gradlew api26Jars` downloads the Paper 26.3 and PacketEvents 2.14.0 jars into `build/api26`. Running `sim.ApiCheck build/classes/java/main build/api26` on Java 25 then verifies that every API member the plugin uses still exists there. With a JDK 25 you can instead compile directly against 26.3 with `-Papi=26`.

## Known limits

- **The statistical aim thresholds are not yet validated on real players.** The quantization math is exact. The pattern and smoothing thresholds come from simulated players. Calibrate them with real recordings (`/prisma record`) and the alert votes.
- **Well-made aim assist is hard to catch.** Small, rounded and randomized corrections look human. Quantization letter B catches assists that move yaw on the pitch step, but heavily smoothed ones can still slip through.
- **ESP is not detected, only starved.** Players in line of sight are still sent and can still be highlighted. The anti-ESP is also the most expensive feature: player pairs grow with the square of the player count. Test it in a real match before production, and check that *you* see everyone you should.
- **Client brands and channels can be spoofed.** They are hints for staff and never lead to an automatic ban.

## Reporting false flags and bypasses

- **False flags and bugs:** open an [issue](../../issues/new/choose). The forms ask for the flag line, the versions and what the player was doing.
- **Bypasses, crashes and exploits:** please do not open a public issue, it would teach the bypass to everyone. See [SECURITY.md](SECURITY.md).
- **Code:** see [CONTRIBUTING.md](CONTRIBUTING.md).

## Project layout

```
src/main/java/dev/prisma/ac/
  check/        aim, combat, movement, world, packet checks
  physics/      exact engine (client physics per protocol)
  prediction/   tolerant prediction engine
  listener/     packet and world listeners, world sampler
  mitigation/   post-flag corrections
  esp/          anti-ESP and anti-xray
  staff/ sus/ vanish/ punish/   staff tools
  gui/          in-game menus and translations (Lang)
  ml/           neural network inference (MX RNN)
  api/          public API
src/banco/      test benches (not in the jar)
tools/          model training, load test
```

## Licensing

PrismaAC is licensed under the **Apache License 2.0**: see [LICENSE](LICENSE) and [NOTICE](NOTICE).

Credits and third-party material are listed in [THIRD-PARTY.md](THIRD-PARTY.md). In short:

- **PacketEvents** (GPL-3.0) is a separate plugin; the jar does not include it.
- **MX's** neural network weights (Unlicense, public domain) are included as `ml/mx-aim-rnn.dat`.
- Techniques studied in GPL projects (Grim, AntiCheatAddition, LiquidBounce) were reimplemented from scratch; no code was copied.

PrismaAC is not affiliated with Mojang, Microsoft, PaperMC or any of the projects above.
