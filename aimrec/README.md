# Prisma Aim Recorder

A mod for Minecraft **1.21.11** (Fabric, client only) that records how you aim and how you click.
PrismaAC uses the recordings to learn what a real player's aim looks like, so the anticheat makes fewer
mistakes with people who play clean.

The mod **only watches**. It sends no packets, does not move your aim and does not change your keys.
It does not use the network: the files stay on your PC until you send them yourself.

## Installation

1. Install **Fabric Loader 0.19.5 or newer** for Minecraft 1.21.11 (from the Fabric site or from your launcher).
2. Put `aimrec-1.0.0.jar` in the `mods` folder of `.minecraft`.
   The Fabric API is not needed: the parts it uses are already inside the jar.
3. Start the game with the Fabric profile.

## How to use it

- Press **F8** to start recording. The red text **REC** appears in the top left corner.
- Press **F8** again to stop it.
- You can change the key in *Options → Controls → Key Binds*, under
  "Aim recording (start/stop)", in the *Miscellaneous* category.

**Play without cheats.** The point of the recordings is to know how a real person aims, so no
modified clients, macros or aim helpers while REC is on.

Normal fights are fine: PvP with friends, mobs, duels. The more varied, the better.

## Where the files go

In the `.minecraft/prisma-aim/` folder, with names like `aim-2026-11-20_21-15-03.csv.gz`.

- Each session has its own file. A new file starts when you join another world or server, and in any case every hour.
- The files are always compressed (`.csv.gz`). An hour of play usually takes a few tens of MB.
- To send them, copy the files from the folder and give them to whoever asked you for them.

## What is in the files (and what is not)

In them: the time, the mouse movement, the sensitivity, the aim (yaw and pitch), the movement, attack and use keys,
your position and speed, the item in your hand, the attack charge, the target near the crosshair
and the hits (landed or missed).

Not in them:

- no IP address and no server name, only "singleplayer" or "multiplayer";
- no account name, UUID or token;
- no names of other players or mobs: they become numbers (1, 2, 3...) that change in every file;
- the chat, the inventory or the world.

## Building it yourself

You need JDK 21. From the `aimrec` folder:

```
./gradlew build
```

The jar ends up in `aimrec/build/libs/aimrec-1.0.0.jar`.
To read the files there is the `bancoMira` task of the main project.
