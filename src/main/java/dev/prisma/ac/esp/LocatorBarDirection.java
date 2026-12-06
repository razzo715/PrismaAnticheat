package dev.prisma.ac.esp;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * a player the anti-ESP hides from a viewer stays on that viewer's locator bar, but only as a direction
 * (an azimuth waypoint), never as a block or a chunk. Who is not hidden keeps the vanilla waypoint.
 *
 * <p>Why it is needed: on Paper and Spigot the server's waypoint check starts with the viewer's {@code canSee}, so
 * {@code hidePlayer} takes the hidden player off the locator bar (the server sends a removal at the first block
 * change of either player). Here the plugin sends the direction itself, with vanilla's rules for who is shown
 * (transmit and receive range: crouching, invisibility, a carved pumpkin or a mob head; the {@code locatorBar}
 * gamerule; spectators; passengers) and vanilla's angle convention, rounded to a step so that a viewer walking around
 * cannot triangulate the position.
 *
 * <p>No Bukkit and no PacketEvents here: the platform reads the world and sends the packets, this class decides.
 * <ul>
 *   <li>{@link Pair}: what one viewer has of one hidden player (main thread).</li>
 *   <li>{@link Filter}: the pairs whose server waypoint packets are dropped, read by the network thread.</li>
 *   <li>{@link #hide} and {@link #release}: the order of the steps when a player is hidden or shown again.</li>
 *   <li>The handover: shown again, the player keeps our direction until the server's first waypoint packet for the
 *       pair replaces it (an UPDATE goes out as a TRACK, see {@link Filter}); if the player leaves, changes world,
 *       goes into vanish, stops transmitting, or the plugin reloads first, our direction is removed
 *       ({@link #dropHandover}, {@link #checkHandover}).</li>
 * </ul>
 */
public final class LocatorBarDirection {

    /** The default rounding of the direction, in degrees. */
    public static final double DEFAULT_STEP = 5.0;
    /** Below this the step is cut to it (vanilla itself updates every half degree). */
    public static final double MIN_STEP = 0.5;
    /** Above this the step is cut to it (a direction rounded more than this says almost nothing). */
    public static final double MAX_STEP = 45.0;
    /**
     * A new direction goes out when the true one is more than a share of a step away from the last one sent: no
     * flicker on a sector's edge. The share is drawn again at random between {@link #HYSTERESIS_MIN} and
     * {@link #HYSTERESIS_MAX} for each direction sent; with a fixed share the moment of an update would tell that the
     * true direction was then exactly the old center plus that share (up to the anti-ESP's turn), much finer than a
     * step.
     */
    public static final double HYSTERESIS_MIN = 0.55;
    /** See {@link #HYSTERESIS_MIN}. */
    public static final double HYSTERESIS_MAX = 0.95;

    /** A waypoint packet: ours carry only an azimuth, or nothing (UNTRACK). */
    public enum Op { NONE, TRACK, UPDATE, UNTRACK }

    private LocatorBarDirection() {
    }

    /** The step from the config, in degrees: cut to [{@link #MIN_STEP}, {@link #MAX_STEP}], not a number = default. */
    public static double step(double degrees) {
        if (Double.isNaN(degrees)) {
            return DEFAULT_STEP;
        }
        return Math.max(MIN_STEP, Math.min(MAX_STEP, degrees));
    }

    /**
     * The angle (radians) the client expects for the waypoint of a player at (sourceX, sourceZ) seen by a viewer at
     * (receiverX, receiverZ): the vector from the source to the receiver turned 90 degrees clockwise ((x, z) becomes
     * (-z, x)), then its atan2(z, x), as the vanilla server computes it.
     */
    public static float azimuth(double sourceX, double sourceZ, double receiverX, double receiverZ) {
        return (float) Math.atan2(receiverX - sourceX, sourceZ - receiverZ);
    }

    /**
     * Vanilla's rules for a player's waypoint on a viewer's locator bar, without the server's visibility check
     * (canSee, which is the hiding itself).
     *
     * @param locatorBar          the {@code locatorBar} gamerule of the world
     * @param sourceSpectator     the hidden player is in spectator mode
     * @param receiverRidesSource the viewer rides the hidden player (directly or through other passengers)
     * @param transmitRange       the hidden player's waypoint transmit range (0: crouching, invisible, head or pumpkin)
     * @param receiveRange        the viewer's waypoint receive range
     * @param distance            the distance between the two (blocks)
     */
    public static boolean shows(boolean locatorBar, boolean sourceSpectator, boolean receiverRidesSource,
                                double transmitRange, double receiveRange, double distance) {
        return locatorBar && !sourceSpectator && !receiverRidesSource && transmitRange > 0.0
                && distance <= Math.min(transmitRange, receiveRange);
    }

    /**
     * The platform's answers for one ordered pair: {@code receiver} is the player looking at the locator bar,
     * {@code source} the one whose dot it would show. Both are asked for exactly that pair, never the reverse: a
     * player hidden from another (or in vanish for them) can still see that other one. Constant-time lookups only.
     */
    public interface Sight<R, S> {
        /** {@code source} is in vanish and {@code receiver} cannot see vanished players. */
        boolean vanished(R receiver, S source);

        /** The anti-ESP hides {@code source} from {@code receiver}. */
        boolean hidden(R receiver, S source);
    }

    /**
     * does the server leave out the
     * vanilla waypoint of {@code source} for {@code receiver}? Yes when the source is in vanish for that receiver (no
     * dot at all), or hidden from that receiver by the anti-ESP (our direction instead). The Fabric mixin asks this
     * where Paper asks the receiver's canSee.
     */
    public static <R, S> boolean ignores(R receiver, S source, Sight<R, S> sight) {
        return sight.vanished(receiver, source) || sight.hidden(receiver, source);
    }

    /** The center of the sector of {@code stepDegrees} that contains {@code angle}, in (-pi, pi]. */
    public static float sector(float angle, double stepDegrees) {
        double step = Math.toRadians(stepDegrees);
        return (float) wrap(Math.rint(angle / step) * step);
    }

    /** An angle brought into (-pi, pi]. */
    public static double wrap(double angle) {
        double a = angle % (2.0 * Math.PI);
        if (a <= -Math.PI) {
            a += 2.0 * Math.PI;
        } else if (a > Math.PI) {
            a -= 2.0 * Math.PI;
        }
        return a;
    }

    /** What one viewer has of one hidden player on its locator bar. Main thread. */
    public static final class Pair {
        private final DoubleSupplier random;
        private boolean sent;
        private float angle;
        private double threshold;
        private boolean handover;

        /** The shares of a step drawn from {@link ThreadLocalRandom}. */
        public Pair() {
            this(() -> ThreadLocalRandom.current().nextDouble());
        }

        /** @param random uniform in [0, 1), the source of the shares of a step (a fixed seed in the benches) */
        public Pair(DoubleSupplier random) {
            this.random = random;
        }

        /** true when the viewer's client has our direction for this player. */
        public boolean sent() {
            return sent;
        }

        /** The direction sent last (meaningful when {@link #sent()}). */
        public float angle() {
            return angle;
        }

        /** Shown again with our direction still on the client, until the server's first packet replaces it. */
        public boolean handover() {
            return handover;
        }

        /** The handover is over: the server's packet took over, or our direction was removed. */
        public void endHandover() {
            handover = false;
        }

        /** A direction goes out: the share of a step that the next one waits for is drawn again. */
        private void aim(float center) {
            angle = center;
            threshold = HYSTERESIS_MIN + (HYSTERESIS_MAX - HYSTERESIS_MIN) * random.getAsDouble();
        }

        /**
         * The player has just been hidden: the client still has the vanilla waypoint (a block or a chunk while the
         * player was visible), which must be replaced (TRACK) or removed (UNTRACK) now, since the server's own
         * removal will be dropped by the filter.
         */
        public Op hide(boolean shows, float trueAngle, double stepDegrees) {
            handover = false;
            if (shows) {
                sent = true;
                aim(sector(trueAngle, stepDegrees));
                return Op.TRACK;
            }
            sent = false;
            return Op.UNTRACK;
        }

        /** While hidden, on the anti-ESP's turn: the packet that brings the client up to date, or NONE. */
        public Op next(boolean shows, float trueAngle, double stepDegrees) {
            if (!shows) {
                if (sent) {
                    sent = false;
                    return Op.UNTRACK;
                }
                return Op.NONE;
            }
            if (!sent) {
                sent = true;
                aim(sector(trueAngle, stepDegrees));
                return Op.TRACK;
            }
            double off = Math.abs(wrap(trueAngle - angle));
            if (off <= threshold * Math.toRadians(stepDegrees)) {
                return Op.NONE;
            }
            float center = sector(trueAngle, stepDegrees);
            if (center == angle) {
                return Op.NONE;
            }
            aim(center);
            return Op.UPDATE;
        }

        /**
         * The pair ends (the player is shown again, leaves, changes world...). With {@code untrack} our direction
         * is removed from the client; without, it stays until the first vanilla waypoint packet replaces it (the
         * handover).
         */
        public Op release(boolean untrack) {
            boolean had = sent;
            sent = false;
            handover = had && !untrack;
            return had && untrack ? Op.UNTRACK : Op.NONE;
        }
    }

    /**
     * The pairs (viewer, hidden player) and what to do with the server's waypoint packets for them. The sets are
     * concurrent: the main thread changes them, the network thread reads them before each waypoint packet.
     */
    public static final class Filter {
        /** What happens to a server waypoint packet. */
        public enum Verdict { PASS, DROP, AS_TRACK }

        /** "viewer:target": hidden by the anti-ESP, every server waypoint packet is dropped. */
        private final Set<String> hidden = ConcurrentHashMap.newKeySet();
        /**
         * "viewer:target": shown again, the first server packet must take over the client's entry: an UPDATE goes
         * out as a TRACK (the client ignores an update for an entry it does not have, or of another type, and the
         * server sends only updates if its connection survived the hiding).
         */
        private final Set<String> restore = ConcurrentHashMap.newKeySet();
        /** The icon (style and color) of each player's last vanilla waypoint, for ours. */
        private final Map<UUID, Object> icons = new ConcurrentHashMap<>();

        static String key(UUID viewer, UUID target) {
            return viewer + ":" + target;
        }

        /** The pair is hidden: from now on the server's packets for it are dropped. Main thread. */
        public void hide(UUID viewer, UUID target) {
            String k = key(viewer, target);
            restore.remove(k);
            hidden.add(k);
        }

        /** The pair is no longer hidden: the server's next packet for it takes over. Main thread. */
        public void release(UUID viewer, UUID target) {
            String k = key(viewer, target);
            hidden.remove(k);
            restore.add(k);
        }

        /** The pair ends with our direction removed: neither hidden nor in a handover. Main thread. */
        public void end(UUID viewer, UUID target) {
            String k = key(viewer, target);
            hidden.remove(k);
            restore.remove(k);
        }

        /** The server's first packet for the pair has not arrived yet since it was shown again. */
        public boolean inHandover(UUID viewer, UUID target) {
            return restore.contains(key(viewer, target));
        }

        /**
         * Ends the handover. @return true if it was still running (no server packet took over in the meantime: the
         * network thread and this call cannot both win).
         */
        public boolean endHandover(UUID viewer, UUID target) {
            return restore.remove(key(viewer, target));
        }

        /** Any pair in a handover, for anyone (main thread: whether the turn must look at shown pairs). */
        public boolean anyHandover() {
            return !restore.isEmpty();
        }

        public boolean isHidden(UUID viewer, UUID target) {
            return hidden.contains(key(viewer, target));
        }

        /** Network thread: a waypoint packet the server is about to send to {@code viewer} about {@code target}. */
        public Verdict onServer(UUID viewer, UUID target, Op op) {
            if (hidden.isEmpty() && restore.isEmpty()) {
                return Verdict.PASS;
            }
            String k = key(viewer, target);
            if (hidden.contains(k)) {
                return Verdict.DROP;
            }
            if (restore.remove(k)) {
                return op == Op.UPDATE ? Verdict.AS_TRACK : Verdict.PASS;
            }
            return Verdict.PASS;
        }

        /**
         * as {@link #onServer(UUID, UUID, Op)}, for a target that may be in vanish for this viewer:
         * then only a removal goes out (no dot at all, whatever the kind), before anything the anti-ESP decides.
         */
        public Verdict onServer(UUID viewer, UUID target, Op op, boolean vanishedForViewer) {
            if (vanishedForViewer) {
                return op == Op.UNTRACK ? Verdict.PASS : Verdict.DROP;
            }
            return onServer(viewer, target, op);
        }

        /** The icon of a player's vanilla waypoint (network thread), or null to forget it. */
        public void icon(UUID target, Object icon) {
            if (icon == null) {
                icons.remove(target);
            } else {
                icons.put(target, icon);
            }
        }

        /** The icon last seen for this player, or null (default style, color from the UUID). */
        public Object icon(UUID target) {
            return icons.get(target);
        }

        /** A player left: every pair with them, either side, and their icon. */
        public void forget(UUID player) {
            String s = player.toString();
            hidden.removeIf(k -> k.startsWith(s) || k.endsWith(s));
            restore.removeIf(k -> k.startsWith(s) || k.endsWith(s));
            icons.remove(player);
        }

        public void clear() {
            hidden.clear();
            restore.clear();
        }

        /** For diagnostics and tests: the pairs hidden now. */
        public int hiddenPairs() {
            return hidden.size();
        }
    }

    /** The platform's side of one pair: the hiding itself and our packet. */
    public interface Client {
        /**
         * The server stops showing the player to the viewer: on Paper hidePlayer (the TAB entry kept), on Fabric the
         * entity tracker and the server's waypoint connection, closed at once (its removal dropped by the filter).
         */
        void hideEntity();

        /** Our packet: TRACK or UPDATE with the azimuth {@code angle}, or UNTRACK. NONE never arrives here. */
        void send(Op op, float angle);
    }

    /**
     * The order when a player is hidden: (1) the filter drops the server's packets for the pair, (2) the server
     * hides the player, (3) our packet replaces the vanilla waypoint the client still has (TRACK with the direction)
     * or removes it (UNTRACK). No block or chunk of a hidden player can go out: before (1) the player was visible,
     * from (1) every server packet for the pair is dropped, and from (2) the server does not make new ones.
     */
    public static void hide(Filter filter, Pair pair, UUID viewer, UUID target, Client client,
                            boolean shows, float angle, double stepDegrees) {
        filter.hide(viewer, target);
        client.hideEntity();
        Op op = pair.hide(shows, angle, stepDegrees);
        client.send(op, pair.angle());
    }

    /**
     * The pair ends, before the server shows the player again (the caller does that after): our direction is removed
     * ({@code untrack}) or left for the server's next packet to replace, then the filter lets the server's packets
     * through, the first one as a TRACK.
     */
    public static void release(Filter filter, Pair pair, UUID viewer, UUID target, Client client, boolean untrack) {
        Op op = pair.release(untrack);
        if (op != Op.NONE) {
            client.send(op, 0.0f);
        }
        if (untrack) {
            filter.end(viewer, target);
        } else {
            filter.release(viewer, target);
        }
    }

    /**
     * the player is shown again and the server decides at once. {@code reveal} runs the server's
     * own decision for the pair, synchronously (the entity tracker, then the waypoint connection: its packet goes
     * through the filter inside the call). Our direction stays until the server's TRACK replaces it, with no gap; if
     * the server sends nothing (crouching, a carved pumpkin, the gamerule off), our direction is removed before this
     * returns. No handover is left open.
     */
    public static void showNow(Filter filter, Pair pair, UUID viewer, UUID target, Client client, Runnable reveal) {
        release(filter, pair, viewer, target, client, false);
        reveal.run();
        dropHandover(filter, pair, viewer, target, client);
    }

    /**
     * The player leaves, changes world, goes into vanish, or the plugin reloads, while shown again: the handover ends,
     * and if our direction is still on the client (no server packet replaced it) it is removed.
     */
    public static void dropHandover(Filter filter, Pair pair, UUID viewer, UUID target, Client client) {
        boolean running = filter.endHandover(viewer, target);
        if (running && pair.handover()) {
            client.send(Op.UNTRACK, 0.0f);
        }
        pair.endHandover();
    }

    /**
     * On the anti-ESP's turn, for a pair shown again: once the server's packet has taken over there is nothing left
     * to do; while our direction is still there, it is removed when vanilla would no longer show the player
     * (crouching, invisible, dead, gamerule off...). If nobody moves, it stays: the direction has not changed.
     */
    public static void checkHandover(Filter filter, Pair pair, UUID viewer, UUID target, Client client,
                                     boolean shows) {
        if (!pair.handover()) {
            return;
        }
        if (!filter.inHandover(viewer, target)) {
            pair.endHandover();
            return;
        }
        if (!shows) {
            dropHandover(filter, pair, viewer, target, client);
        }
    }
}
