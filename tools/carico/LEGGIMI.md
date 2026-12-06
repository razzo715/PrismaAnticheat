# Load test with bots (mineflayer)

Measures how much PrismaAC costs with many players. First used on 2026-10-10, with 20 and 50 bots.

## What you need

- Node.js and mineflayer 4.39.0 (it supports 1.21.11), in a folder of its own:
  `npm install mineflayer@4.39.0 --ignore-scripts`.
- A test server in offline mode (the bots have no Mojang account),
  reachable only from this PC: `online-mode=false` and
  `server-ip=127.0.0.1` in server.properties. Never on a real server.

## Bots

```
node carico.js <mineflayer-folder> 127.0.0.1 <port> <count> <seconds> <prefix>
```

Each bot walks, runs, jumps, turns its view slowly, hits whoever is
near and digs. The choices come from fixed random numbers per bot name:
two runs with the same names make the same choices. 10 bots per
process is best (more processes in parallel).

## Measuring

1. The tick: `mspt` and `tps` from the server console.
2. The CPU, with Java Flight Recorder (included in the JDK, local file):
   `jcmd <pid> JFR.start name=carico settings=profile duration=60s filename=carico.jfr`.
3. To read it:
   `jfr print --json --stack-depth 64 --events jdk.ExecutionSample carico.jfr > carico.json`,
   then `python -I jfrsum.py carico.json`. It prints the samples per thread
   (main, network), how many are inside PrismaAC, and the totals of anti-ESP,
   anti-xray and Paper's tracker.

To compare two jars: copy the world before the first run and put it back
before each run. The bots explore, the world grows and fills with
animals, and later runs cost more with the same code.
