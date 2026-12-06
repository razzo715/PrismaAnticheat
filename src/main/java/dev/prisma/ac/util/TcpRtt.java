package dev.prisma.ac.util;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A player's real NETWORK ping, measured by the server's operating system on the TCP connection (0.12.1).
 *
 * <h3>Why it is real</h3>
 * The TCP acknowledgements (ACK) of the data the server sends to the player are written by the player's
 * operating system, not by Minecraft: a FakeLag that holds packets back inside the client cannot delay them. The
 * server kernel keeps, for each connection, the round-trip time estimate ({@code tcpi_rtt}).
 *
 * <h3>When it is available</h3>
 * Only on Linux with Netty's epoll transport (Paper's normal one on Linux): {@code EpollSocketChannel
 * .tcpInfo().rtt()}, in microseconds. Read via reflection (no compile-time dependency on Netty). On
 * Windows (NIO) and behind a proxy (Velocity, BungeeCord: the TCP connection is with the proxy, not with the
 * player) it is not available, and whoever uses it must stay silent.
 */
public final class TcpRtt {

    private static final Map<Class<?>, Method[]> METHODS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Method> WRITABLE = new ConcurrentHashMap<>();
    private static final Method[] NONE = new Method[0];

    private TcpRtt() {
    }

    /**
     * @param channel the player's Netty channel ({@code User.getChannel()})
     * @return the network ping in milliseconds, or -1 if it cannot be measured
     */
    public static double millis(Object channel) {
        if (channel == null) {
            return -1.0;
        }
        Method[] m = METHODS.computeIfAbsent(channel.getClass(), TcpRtt::find);
        if (m.length == 0) {
            return -1.0;
        }
        try {
            // clogged channel (chunks queued on a slow line): the PING would wait in the buffer, and that wait
            // counts in the game ping but not in the network ping. No sample.
            Method writable = WRITABLE.computeIfAbsent(channel.getClass(), TcpRtt::findWritable);
            if (writable != null && !((Boolean) writable.invoke(channel))) {
                return -1.0;
            }
            Object info = m[0].invoke(channel);
            if (info == null) {
                return -1.0;
            }
            if (m.length > 3 && m[2] != null && m[3] != null) {
                long unacked = ((Number) m[2].invoke(info)).longValue();
                long cwnd = ((Number) m[3].invoke(info)).longValue();
                if (cwnd > 0L && unacked >= cwnd) {
                    return -1.0;
                }
            }
            long micros = ((Number) m[1].invoke(info)).longValue();
            return micros > 0L ? micros / 1000.0 : -1.0;
        } catch (Throwable closedOrUnsupported) {
            return -1.0;
        }
    }

    private static Method findWritable(Class<?> type) {
        try {
            return type.getMethod("isWritable");
        } catch (Throwable none) {
            return null;
        }
    }

    private static Method[] find(Class<?> type) {
        try {
            Method tcpInfo = type.getMethod("tcpInfo");
            Class<?> info = tcpInfo.getReturnType();
            Method rtt = info.getMethod("rtt");
            Method unacked = null;
            Method cwnd = null;
            try {
                unacked = info.getMethod("unacked");
                cwnd = info.getMethod("sndCwnd");
            } catch (Throwable older) {
                // without it: no clog check
            }
            return new Method[]{tcpInfo, rtt, unacked, cwnd};
        } catch (Throwable notEpoll) {
            return NONE;
        }
    }

}
