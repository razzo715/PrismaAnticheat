package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CHECK - Packet limit (anti-crash).
 *
 * The work is done by {@link dev.prisma.ac.listener.PacketLimiter}: it counts each
 * player's packets, blocks the excess or oversized ones and
 * kicks whoever floods the server. This check only serves to deliver
 * what happened to where everything else goes: staff alerts,
 * flag history, statistics, per-check punishment if you want it.
 *
 * A burst produces at most one flag per second per packet type:
 * ten thousand fake clicks are not ten thousand alerts.
 */
public final class PacketLimitCheck extends Check {

    private final Map<String, Long> lastReport = new ConcurrentHashMap<>();

    public PacketLimitCheck(PlayerData data) {
        super(data, "Packet", "packetlimit");
    }

    /** From the limiter (Netty thread): {@code kind} = limit type, {@code info} = detail. */
    public void report(String kind, String info) {
        long now = Clock.millis();
        Long last = lastReport.get(kind);
        if (last != null && now - last < 1000L) {
            return;
        }
        lastReport.put(kind, now);
        fail(info);
    }
}
