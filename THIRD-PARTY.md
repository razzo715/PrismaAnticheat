# Third-party projects

PrismaAC is released under the Apache License 2.0. It contains no code copied from anticheats with copyleft licenses. From those projects it took techniques and ideas, then reimplemented them from scratch.

It ships exactly one third-party data file: the weights of MX's neural network, which are in the public domain.

This file lists where everything comes from, because credit is due and because some licenses require it.

## Permissive licenses: code could be reused

Code from these projects may be reused as long as the copyright notice is kept. So far only one idea has been taken, not code, but attribution is still due.

| Project | License | What came from it |
|---|---|---|
| AntiGuard (Copyright (c) 2026 TheMille-Dev) | MIT | the Jump Boost guard in the `fly` check |
| Minecraft-Anti-Cheat (Copyright (c) 2025 nuekkis) | MIT | nothing so far |
| AvAAntiCheat | Apache 2.0 | nothing so far |

If real code is ever copied from one of these, its full copyright notice must be added to this file.

## Copyleft licenses: code is NOT copied

These projects are GPL-3.0. Copying even a few lines would put that code under GPL-3.0 terms, which is incompatible with distributing PrismaAC under Apache 2.0 alone. They were read to understand how they work, and the techniques were rewritten from scratch. Copyright protects code as written, not ideas or algorithms.

| Project | License | Techniques reimplemented |
|---|---|---|
| Grim | GPL-3.0 | see [the Grim row below](#grim-in-detail) |
| AntiCheatAddition | GPL-3.0 | scaffold (angle, sprint, safewalk); rotations in round steps |
| LiquidBounce | GPL-3.0 | aim lock, scaffold reset and the exact attack cooldown (ideas and algorithms, rewritten) |
| Paper (anti-xray) | GPL-3.0 | only the idea of the two modes (hide covered blocks / fill with fake ores); PrismaAC's anti-xray works on packets through PacketEvents and is written from scratch |
| PacketEvents (retrooper) | GPL-3.0 | the packet library. PrismaAC uses it as a **separate plugin** and does not bundle it (see below) |

### Grim in detail

Grim (GPL-3.0) is the project PrismaAC studied most. These techniques were reimplemented from scratch:

- the advantage model (OffsetHandler) and the bad packets family;
- in the `jesus` check, water without a collision box;
- elytra physics with candidate inputs (PredictionEngineElytra) and the elytra packet rules (ElytraA..I);
- the scaffolding family: RotationPlace, PositionPlace, FarPlace, FabricatedPlace, MultiPlace, DuplicateRotPlace and InvalidPlace;
- the breaking family: FastBreak with a millisecond budget, MultiBreak, FarBreak and NoSwingBreak;
- SprintA/D;
- counting the client's movements per tick;
- the entity replica for the hitbox check: positions sent, transactions and client interpolation;
- the dig range used by the nuker check (WrongBreak).

### PacketEvents is not bundled

PacketEvents is declared as an optional dependency (`softdepend`) and compiled against as `compileOnly`, so none of its code is in the PrismaAC jar.

If it is missing, the administrator's server downloads `packetevents-spigot-2.14.0.jar` from the official GitHub release (`packetevents.autoInstall`). The download is checked against its SHA-256 fingerprint. Set `packetevents.autoInstall: false` to install it yourself.

## Public domain

| Project | License | What came from it |
|---|---|---|
| MX (kireiko) | Unlicense | finite differences, triplets, the heuristic container, and mitigation instead of punishment. Also the aim neural network weights `m1-rnn.dat`, in the jar as `ml/mx-aim-rnn.dat` (byte-identical), with its inference and input features rewritten using the same computations (stacked Bi-LSTM, LayerNorm, attention; statistical preprocessor), and the idea of 1/142 slider steps for sensitivity |

The Unlicense does not require a copyright notice; credit is still due.

## Public techniques

| Technique | Source | Use |
|---|---|---|
| "Sign translation vulnerability" (translation keys resolved by the sign editor) | publicly documented (wurst.wiki; reports on the Meteor Client repository) | the `modcheck` check, written from scratch with PacketEvents |

## Cheats analyzed in order to defend against them

| Project | License | Note |
|---|---|---|
| Wurst / KillauraLegit | GPL-3.0 | analyzed to build defenses against it; no code taken |
| LiquidBounce, Meteor, Raven | various | simulated in the test benches to measure detection; nothing from them is in the plugin |
