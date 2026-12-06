package dev.prisma.ac.check.packet;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.util.Clock;

/**
 * CHECK - Auto respawn (0.12): respawning without waiting for the death screen.
 *
 * <h3>The vanilla rule</h3>
 * When the player dies the client opens the death screen
 * (DeathScreen) and keeps the "Respawn" buttons DISABLED for 20 ticks, a
 * whole second (DeathScreen.delayTicker): it prevents respawning by
 * mistake with a click from a fight. The server respawns anyone who
 * sends it PERFORM_RESPAWN, even immediately. An "AutoRespawn" module sends the
 * packet the same instant it receives the death: 50-150 ms later,
 * the ping time.
 *
 * <h3>What is measured</h3>
 * From the death (PlayerDeathEvent, main thread) to the respawn request
 * (CLIENT_STATUS, Netty). An honest player sends it at least 1000 ms + ping later:
 * the death packet has to arrive, the screen has to open, the second has to
 * pass, the hand has to click, the packet has to come back. Below {@code minMs}
 * (700: 300 ms of tolerance for the client's tick counting) it is
 * impossible. Deterministic: a single case is enough ({@code maxBuffer: 0.5}).
 *
 * <h3>What does NOT count</h3>
 * The {@code doImmediateRespawn} gamerule (the client respawns on its own,
 * without a screen), Bedrock (Geyser has its own screen), plugins that
 * respawn the player server-side (no packet arrives from the
 * client). Does not punish by default.
 */
public final class AutoRespawnCheck extends Check {

    private volatile long deathAt;
    private volatile boolean immediate;

    public AutoRespawnCheck(PlayerData data) {
        super(data, "Packet", "autorespawn");
    }

    /** MAIN THREAD, PlayerDeathEvent: the player has just died. */
    public void onDeath(boolean immediateRespawn) {
        this.deathAt = Clock.millis();
        this.immediate = immediateRespawn;
    }

    /** Netty thread: CLIENT_STATUS with PERFORM_RESPAWN. */
    public void onRespawnRequest() {
        long died = deathAt;
        deathAt = 0L;
        if (!isEnabled() || died == 0L || immediate || data.isBedrockClient()) {
            return;
        }
        long since = Clock.millis() - died;
        if (since > 60_000L) {
            return; // screen left open: it is not a reaction
        }
        long min = (long) setting("minMs", 700.0);
        if (since < min) {
            increaseBuffer(1.0, setting("maxBuffer", 0.5), dev.prisma.ac.gui.Lang.t("rinasce ", "respawns ") + since + dev.prisma.ac.gui.Lang.t(" ms dopo la morte (i pulsanti", " ms after death (the buttons")
                    + dev.prisma.ac.gui.Lang.t(" della schermata di morte restano spenti per 1000 ms)", " of the death screen stay disabled for 1000 ms)"));
        } else {
            decreaseBuffer(setting("reward", 0.5));
        }
    }
}
