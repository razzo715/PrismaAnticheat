package dev.prisma.ac.check;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.platform.Platform;
import dev.prisma.ac.data.RotationUpdate;

/**
 * Base of every check.
 *
 * The model is the classic "buffer + violation level" one:
 *  - every suspicious tick raises the buffer,
 *  - every clean tick lowers it (decay),
 *  - when the buffer exceeds the threshold a violation fires and the buffer resets.
 *
 * Decay is the part people forget, and it is what prevents bans
 * after three hours of play from accumulated noise.
 */
public abstract class Check {

    protected final PlayerData data;
    private final String name;
    private final String category;

    protected double buffer;
    private double violations;

    protected Check(PlayerData data, String category, String name) {
        this.data = data;
        this.category = category;
        this.name = name;
    }

    /**
     * Called on every rotation packet with real movement.
     * It is no longer abstract: the movement and world checks do not look at
     * rotations and must not be forced to write an empty method.
     */
    public void onRotation(RotationUpdate update) {
    }

    /** Called on every packet that changes the position. */
    public void onMovement(dev.prisma.ac.data.MovementUpdate update) {
    }

    /** Called from the MAIN THREAD when the player places a block. */
    public void onBlockPlace(dev.prisma.ac.data.PlaceInfo info) {
    }

    /** Called from the MAIN THREAD when a hit by the player lands. */
    public void onAttackContext(dev.prisma.ac.data.AttackInfo info) {
    }

    /** Called for the raw signals extracted from the packets. */
    public void onPacketSignal(dev.prisma.ac.data.PacketSignal signal) {
    }

    /** Called when the player attacks an entity. */
    public void onAttack() {
    }

    /**
     * Enabled in the config AND not stopped for this player right now: timed
     * exemption (API, /prisma exempt), world or region without this check.
     * Stopped means it does not even compute: no setbacks or cancelled
     * clicks while a plugin launches the player.
     */
    protected boolean isEnabled() {
        return settings().isCheckEnabled(name) && !gated();
    }

    /** Stopped for this player (exemption, zone). */
    private boolean gated() {
        return data.getGate().blocks(name, category, dev.prisma.ac.util.Clock.millis());
    }

    /**
     * The current settings. Without the plugin (bench) the default
     * values written in the checks are used.
     */
    private static dev.prisma.ac.Settings settings() {
        Platform platform = Platform.get();
        return platform == null ? FACTORY : platform.settings();
    }

    private static final dev.prisma.ac.Settings FACTORY = new dev.prisma.ac.Settings();

    /**
     * Only for the bench: receives the violations when the plugin is not
     * there. In production it stays null and is never touched.
     */
    public static volatile java.util.function.BiConsumer<Check, String> testSink;

    /**
     * true if the check must not run right now.
     *
     * The "combat only" gate was on for everyone. On a session
     * recorded with an active killaura it turned out that the player had
     * never hit any entity: inCombat was false on ALL 5267
     * rows, so every check stayed stopped and the anticheat looked at nothing.
     * Without the gate, the same trace produces 6 heuristic flags and 5 smoothing ones,
     * and the legit trace produces zero.
     *
     * So now the gate is per-check: it is kept only by those that make no sense at all
     * without a target or without a hit (snap, factor, target).
     */
    protected boolean isOutOfScope(double defaultWindow) {
        if (setting("combatOnly", 0.0) < 0.5) {
            return false;
        }
        return !data.isInCombat((long) setting("combatWindow", defaultWindow));
    }

    protected double setting(String key, double fallback) {
        return settings().getCheckValue(name, key, fallback);
    }

    /**
     * Raises the buffer and, if it exceeds the threshold, records the violation.
     * v8: synchronized. Some checks receive events both from the network thread
     * and from the main thread (placements, breaks, hits), and two simultaneous
     * updates could lose an increment or count two violations.
     */
    protected synchronized void increaseBuffer(double amount, double limit, String info) {
        if (silencedByRiptide()) {
            return; // a Riptide window builds no buffer that could flag after it
        }
        this.buffer = Math.min(this.buffer + amount, limit * 3.0);
        data.debug("&7" + name + " buffer: " + Math.round(buffer * 100.0) / 100.0 + "/" + limit + " " + info);
        if (this.buffer > limit) {
            this.buffer = 0.0;
            fail(info);
        }
    }

    /** Lowers the buffer after a clean tick. */
    protected synchronized void decreaseBuffer(double amount) {
        this.buffer = Math.max(0.0, this.buffer - amount);
    }

    /** 0.12: combat checks that count as aim evidence (second opinion for the network). */
    private static final java.util.Set<String> AIM_LIKE = java.util.Set.of(
            "reaction", "silentaura", "switchaura", "killaura", "aurabot", "triggerbot");

    /**
     * the Movement checks that keep flagging inside a Riptide window. The exact engine ({@code physics})
     * and its Riptide model ({@code riptidephysics}) judge the launch and the spin tick by tick; the timer checks
     * count packets, which a launch does not change; the vehicle checks never see a launch (no Riptide while riding).
     */
    private static final java.util.Set<String> RIPTIDE_KEEP = java.util.Set.of(
            "physics", "riptidephysics", "timer", "timerdeficit",
            "boatphysics", "boatfly", "horsephysics", "pigphysics", "striderphysics", "mountspeed", "nosaddle");

    /** checks of another category that judge the player's own movement, silent in the window as well. */
    private static final java.util.Set<String> RIPTIDE_SILENT_TOO = java.util.Set.of("movefix");

    /**
     * on the user's call, every other Movement check (the old engine's: speed, fly, noslow, jesus, nofall,
     * noweb, elytra, noclip...) and movefix stay silent while a Riptide launch may be going on
     * ({@link PlayerData#inRiptideWindow}: the server's flag as sampled, or the window from the release). It still
     * computes, so its state stays in step, but it raises no buffer and records no violation: no alert and none of
     * the mitigations applied on a flag. The one left is anticactus's cactus damage, applied by the main thread
     * whenever the client dodged it: vanilla damage, the same for an honest player in or out of a launch.
     * riptidephysics watches the spin.
     */
    protected final boolean silencedByRiptide() {
        return (category.equals("Movement") && !RIPTIDE_KEEP.contains(name) || RIPTIDE_SILENT_TOO.contains(name))
                && data.inRiptideWindow();
    }

    /** Records a violation, applies the mitigation and notifies the staff. */
    protected synchronized void fail(String info) {
        // v8.2: staff in vanish fly, teleport, pass through things: no
        // alerts, no cancelled hits, no punishments.
        // Exemptions and zones here too: some checks flag without going through isEnabled().
        if (gated()) {
            return;
        }
        // the old engine's movement checks are silent during a Riptide launch (see silencedByRiptide)
        if (silencedByRiptide()) {
            return;
        }
        // Staff in vanish, or another plugin cancelling the flag through the API (jump pads, minigames...).
        Platform running = Platform.get();
        if (running != null && !running.allowFlag(data, this, info, setting("punishable", 0.0) >= 0.5)) {
            return;
        }
        // Replay: the flag ends up among the events of the last seconds.
        data.getReplay().event(dev.prisma.ac.util.Clock.millis(), "FLAG", category + " " + name + ": " + info);
        this.violations++;
        // 0.12: the MX network (rnn) alone cannot tell apart someone chasing a player who
        // strafes: it flags only if another aim or aura check has just
        // flagged. This is where we note when.
        // derp is in the Aim category but it is not combat aim: it does not arm the network.
        // hugeturn is new and not yet confirmed in game: like stillsnap, it does not arm it either.
        // Nor fixedrange: a measure over many locks, not a moment of aim.
        if (!name.equals("rnn") && !name.equals("derp") && !name.equals("hugeturn") && !name.equals("fixedrange")
                && (category.equals("Aim") || AIM_LIKE.contains(name))) {
            data.noteAimFlag(dev.prisma.ac.util.Clock.millis());
        }
        double weight = setting("vlWeight", 1.0);
        data.addVl(weight);

        // Only the checks you marked as reliable can lead to a ban.
        // By default these are the two deterministic ones: the others only flag.
        if (setting("punishable", 0.0) >= 0.5) {
            data.addPunishVl(weight);
        }

        // Mitigation before punishment: it costs an innocent little and takes away
        // all the advantage from a cheater, so it can be enabled even with
        // thresholds we are not yet sure of. 0.12.1: for each kind of check
        // (pulled back, cancelled blocks, cancelled hits...): Mitigation.
        dev.prisma.ac.mitigation.Mitigation.apply(category, name, data, this::setting);

        if (running == null) {
            java.util.function.BiConsumer<Check, String> sink = testSink;
            if (sink != null) {
                sink.accept(this, info);
            }
            return;
        }
        running.handleViolation(data, this, info);
    }

    public String getName() {
        return name;
    }

    public String getCategory() {
        return category;
    }

    public double getViolations() {
        return violations;
    }

    public double getBuffer() {
        return buffer;
    }
}
