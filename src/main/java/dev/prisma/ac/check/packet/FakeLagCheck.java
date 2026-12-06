package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.MathUtil;

import java.util.Arrays;

/**
 * CHECK - Constant fake lag (0.12.1): the client adds a fixed delay to everything it sends.
 *
 * <h3>The idea</h3>
 * A "constant" FakeLag (ping always 100 ms higher) holds back all of the client's packets equally: the order
 * stays correct ({@code pingspoof} does not see it) and there are no bursts ({@code blink} does not see it either).
 * But there are TWO pings:
 * <ul>
 *   <li><b>network</b>: the round-trip time of the TCP connection, measured by the server's operating system
 *       on the acknowledgements (ACKs) sent by the player's operating system. The cheat does not touch it
 *       (see {@link dev.prisma.ac.util.TcpRtt});</li>
 *   <li><b>game</b>: how long the client takes to answer Minecraft's PINGs (the transactions). We take the
 *       MINIMUM of each second: the client answers on the next frame, and out of about twenty PINGs per second at
 *       least one arrives just before a frame, so the minimum is almost the network ping.</li>
 * </ul>
 * The delay added by the client is the difference. A vanilla client sits at a few tens of milliseconds (the frame,
 * the main thread); with a constant fake lag the difference is high AND stable.
 *
 * <h3>Rule</h3>
 * One sample per second; windows of {@code window} samples. The window is suspicious if the median of the
 * difference exceeds {@code minExcessMs} and the lowest quartile also exceeds {@code minExcessMs} x
 * {@code stableRatio} (a slow client at low FPS has large but very variable differences; a lag spike does not).
 * {@code maxBuffer} suspicious windows in a row (minus decay) = flag. Report only.
 *
 * <h3>When it stays silent</h3>
 * Without a network ping (Windows server, non-epoll transport), behind a proxy (Velocity/BungeeCord: the
 * TCP connection is with the proxy), Bedrock players (Geyser), stalled transactions. Network lag simulated at
 * system level (programs like clumsy) ALSO raises the network ping: that cannot be seen, and it is not the
 * client's fake lag.
 */
public final class FakeLagCheck extends Check {

    private double[] excess = new double[0];
    private int filled;
    private double score;
    private volatile double lastTcpMs = -1.0;
    private volatile double lastExcessMs = Double.NaN;

    public FakeLagCheck(PlayerData data) {
        super(data, "Packet", "fakelag");
    }

    /** For /prisma info: the last measured network ping (ms), -1 if there is none. */
    public double getLastTcpMs() {
        return lastTcpMs;
    }

    /** For /prisma info: the last difference between the game ping and the network ping (ms). */
    public double getLastExcessMs() {
        return lastExcessMs;
    }

    /**
     * Main thread, once per second.
     *
     * @param tcpMs network ping (TCP), -1 if not measurable
     * @param appMs minimum over the last second of the response time to game PINGs, -1 if there is none
     */
    public void onSample(double tcpMs, double appMs) {
        lastTcpMs = tcpMs;
        if (tcpMs <= 0.0 || appMs < 0.0 || !isEnabled() || data.isBedrockClient()
                || !data.getTransactions().isWorking()) {
            lastExcessMs = Double.NaN;
            return;
        }
        double e = appMs - tcpMs;
        lastExcessMs = e;
        int window = Math.max(10, (int) setting("window", 30.0));
        if (excess.length != window) {
            excess = new double[window];
            filled = 0;
        }
        excess[filled++] = e;
        if (filled < window) {
            return;
        }
        filled = 0;
        double[] sorted = excess.clone();
        Arrays.sort(sorted);
        double median = sorted[sorted.length / 2];
        double lowQuarter = sorted[sorted.length / 4];
        double minExcess = setting("minExcessMs", 100.0);
        boolean suspicious = median >= minExcess && lowQuarter >= minExcess * setting("stableRatio", 0.7);
        data.debug(dev.prisma.ac.gui.Lang.t("&7fakelag finestra: in piu' mediana ", "&7fakelag window: median excess ") + MathUtil.round(median, 0) + dev.prisma.ac.gui.Lang.t(" ms, quarto basso ", " ms, low quartile ")
                + MathUtil.round(lowQuarter, 0) + dev.prisma.ac.gui.Lang.t(" ms (rete ", " ms (network ") + MathUtil.round(tcpMs, 0) + " ms)");
        if (suspicious) {
            score += 1.0;
            if (score > setting("maxBuffer", 2.0)) {
                score = 0.0;
                fail(dev.prisma.ac.gui.Lang.t("risposte ", "replies ") + Math.round(median) + dev.prisma.ac.gui.Lang.t(" ms piu' lente della rete per ", " ms slower than the network for ") + window
                        + dev.prisma.ac.gui.Lang.t(" s (rete ", " s (network ") + Math.round(tcpMs) + dev.prisma.ac.gui.Lang.t(" ms, gioco ", " ms, game ") + Math.round(tcpMs + median)
                        + dev.prisma.ac.gui.Lang.t(" ms): fake lag, oppure VPN/proxy/satellite sulla sua linea", " ms): fake lag, or VPN/proxy/satellite on their connection"));
            }
        } else {
            score = Math.max(0.0, score - setting("decay", 1.0));
        }
    }
}
