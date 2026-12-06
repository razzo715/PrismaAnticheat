"""Summary of a JFR recording: how much CPU belongs to PrismaAC (and to PacketEvents), per thread.

Usage: python -I jfrsum.py <file.json from `jfr print --json --events jdk.ExecutionSample`>
"""
import json
import sys
from collections import Counter

data = json.load(open(sys.argv[1], encoding="utf-8"))
events = data["recording"]["events"]

total = Counter()
prisma = Counter()
pe = Counter()
self_prisma = Counter()
incl_prisma = Counter()


def group(thread):
    name = thread or ""
    if name == "Server thread":
        return "main"
    if "Netty" in name or "netty" in name or "epoll" in name.lower():
        return "network"
    return "other"


for e in events:
    v = e["values"]
    th = v.get("sampledThread") or {}
    g = group(th.get("javaName") or th.get("osName"))
    frames = (v.get("stackTrace") or {}).get("frames") or []
    names = []
    for f in frames:
        m = f.get("method") or {}
        t = (m.get("type") or {}).get("name", "").replace("/", ".")
        names.append(t + "." + m.get("name", ""))
    total[g] += 1
    if any(n.endswith("VisibilityService.tick") for n in names):
        incl_prisma["== anti-ESP (VisibilityService.tick)"] += 1
    if any(n.endswith("AntiXrayService.onPacketSend") for n in names):
        incl_prisma["== anti-xray (AntiXrayService.onPacketSend)"] += 1
    if any(n.endswith("ChunkMap.newTrackerTick") for n in names):
        incl_prisma["== Paper tracker (newTrackerTick)"] += 1
    if any(n.startswith("dev.prisma.ac") for n in names):
        prisma[g] += 1
        # the first PrismaAC frame from the top = where the time is spent (calls outside included)
        for n in names:
            if n.startswith("dev.prisma.ac") and "$$Lambda" not in n:
                self_prisma[n] += 1
                break
        seen = set()
        for n in names:
            if n.startswith("dev.prisma.ac"):
                top = n.rsplit(".", 1)[0] if "$$Lambda" not in n else None
                if top is None:
                    continue
                if top not in seen:
                    seen.add(top)
                    incl_prisma[top] += 1
    elif any("retrooper" in n for n in names):
        pe[g] += 1

print("CPU samples per thread (each sample ~10-20 ms of CPU):")
for g in ("main", "network", "other"):
    t = total[g]
    if t:
        print(f"  {g:7s} {t:6d}  PrismaAC {prisma[g]:5d} ({100.0 * prisma[g] / t:4.1f}%)"
              f"  PacketEvents only {pe[g]:5d} ({100.0 * pe[g] / t:4.1f}%)")
all_t = sum(total.values())
all_p = sum(prisma.values())
print(f"  total   {all_t:6d}  PrismaAC {all_p:5d} ({100.0 * all_p / max(1, all_t):4.1f}%)")
print("\nPrismaAC methods highest in the stack:")
for n, c in self_prisma.most_common(15):
    print(f"  {c:5d}  {n}")
print("\nPrismaAC classes (inclusive time):")
for n, c in incl_prisma.most_common(15):
    print(f"  {c:5d}  {n}")
