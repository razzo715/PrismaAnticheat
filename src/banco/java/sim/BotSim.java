package sim;

import dev.prisma.ac.check.combat.AuraBotCheck;
import dev.prisma.ac.check.combat.HitRaycast;
import dev.prisma.ac.check.combat.HitboxMath;
import dev.prisma.ac.staff.test.AuraBot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * 0.12: bench of the AURABOT test (the invisible bot behind the player's back).
 *
 * Each test lasts 6 seconds (120 ticks), like the default one. The server
 * moves the bot with the same orbit as BotTest (AuraBot.orbitStep/at) and
 * records its positions with the send time (AuraBot.recordSent); the client
 * receives them after the downstream latency (in order) and slides them over 3 ticks
 * like vanilla. The same for the opponents.
 *
 * The vanilla client hits the FIRST entity on the ray of the tick's view, within
 * reach (3 blocks), as it sees it: if it is the bot, the hit goes to the
 * server and AuraBotCheck.classify judges it with the same boxes it would use
 * in game (bot: ping window + 400 ms; others: server position +0.6 and
 * client view +0.2). The verdict of the test is AuraBotCheck.verdict.
 *
 * Humans: duel, surrounded with flicks toward whoever is behind (continuous clicks
 * even during the flick), spinner clicking the air, opponent above,
 * mob behind the back. Cheats: aura without rotations (10 CPS or with the cooldown),
 * silent aura (rotation on the target only in the packet), switch, aura
 * with a 180-degree field of view, "smooth" aura rotating at 40 degrees per tick.
 *
 * Arguments: tests per scenario and network (default 300).
 */
public final class BotSim {

    /** Above the head (default: height 3.1). */
    static final double ABOVE = 3.1;
    /** How far behind the back of the head, like BotTest (tests: -Dbot.back=...). */
    static final double BACK = Double.parseDouble(System.getProperty("bot.back", "0.5"));
    /** Fallback spot behind the shoulders (low ceiling): distance 2.2, 1.5 above the feet. */
    static final double RADIUS = 2.2;
    static final double HEIGHT = 1.5;
    static final double ORBIT = 30.0;
    static final double REACH = 3.0;
    static final double EYE = 1.62;
    static final int TEST_TICKS = 120;

    /** Network: average ping (round trip) and variation (+/-) of each leg. */
    static final class Net {
        final String name;
        final int rtt;
        final int jitter;

        Net(String name, int rtt, int jitter) {
            this.name = name;
            this.rtt = rtt;
            this.jitter = jitter;
        }

        int leg(Random r) {
            return Math.max(1, rtt / 2 + (jitter == 0 ? 0 : r.nextInt(2 * jitter + 1) - jitter));
        }
    }

    /** An entity as seen by the client: incoming packets and interpolation over 3 ticks. */
    static final class Remote {
        final ArrayDeque<double[]> inbox = new ArrayDeque<>();
        double x;
        double y;
        double z;
        double tx;
        double ty;
        double tz;
        int steps;
        boolean init;
        long lastArrival;

        void send(double px, double py, double pz, long at, int down) {
            long arrival = Math.max(lastArrival, at + down);
            lastArrival = arrival;
            inbox.addLast(new double[]{px, py, pz, arrival});
        }

        /** Start of the client tick: the packets that arrived. */
        void receive(long now) {
            while (!inbox.isEmpty() && inbox.peekFirst()[3] <= now) {
                double[] p = inbox.pollFirst();
                if (!init) {
                    x = tx = p[0];
                    y = ty = p[1];
                    z = tz = p[2];
                    init = true;
                } else {
                    tx = p[0];
                    ty = p[1];
                    tz = p[2];
                    steps = 3;
                }
            }
        }

        /** End of the client tick: one interpolation step. */
        void lerp() {
            if (steps > 0) {
                x += (tx - x) / steps;
                y += (ty - y) / steps;
                z += (tz - z) / steps;
                steps--;
            }
        }

        double[] box() {
            return AuraBot.box(x, y, z);
        }
    }

    /** A real opponent (or a mob): position on the server. */
    static final class Enemy {
        double x;
        double y;
        double z;
        double angle;
        double dist;
        double spin;
        final Remote view = new Remote();
        boolean jumps;
        double jumpPhase;
    }

    enum Kind { HUMAN, AURA_NOROT, AURA_NOROT_COOLDOWN, AURA_SILENT, AURA_SWITCH, AURA_FOV, AURA_SMOOTH }

    /** A scenario. */
    static final class Scenario {
        final String name;
        final Kind kind;
        /** Opponents around, distance, and whether the player chases a random one with flicks. */
        final int enemies;
        final double enemyMin;
        final double enemyMax;
        final boolean surround;
        final boolean spin;
        final boolean elevated;
        final boolean mobs;
        /** Bot in the fallback spot behind the shoulders instead of above the head. */
        boolean behind;
        /** View pointing upward (from 40 to 85 degrees). */
        boolean lookUp;

        Scenario behind() {
            this.behind = true;
            return this;
        }

        /** Does not turn: stares at the sky. */
        boolean still;

        Scenario still() {
            this.still = true;
            return this;
        }

        Scenario lookUp() {
            this.lookUp = true;
            return this;
        }

        Scenario(String name, Kind kind, int enemies, double enemyMin, double enemyMax,
                 boolean surround, boolean spin, boolean elevated, boolean mobs) {
            this.name = name;
            this.kind = kind;
            this.enemies = enemies;
            this.enemyMin = enemyMin;
            this.enemyMax = enemyMax;
            this.surround = surround;
            this.spin = spin;
            this.elevated = elevated;
            this.mobs = mobs;
        }
    }

    static final class Result {
        int tests;
        int suspect;
        int doubt;
        int out;
        int empty;
        int covered;
        int unknown;
        int air;
    }

    public static void main(String[] args) {
        int perCase = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        Net[] nets = {new Net("50+-10", 50, 10), new Net("150+-50", 150, 50), new Net("300+-150", 300, 150)};
        Scenario[] humans = {
                new Scenario("H duel (opponent in front, turning)", Kind.HUMAN, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("H surrounded, flicks toward whoever is behind", Kind.HUMAN, 3, 2.0, 3.6, true, false, false, false),
                new Scenario("H spinner clicking the air", Kind.HUMAN, 0, 0, 0, false, true, false, false),
                new Scenario("H opponent above (jumps, steps)", Kind.HUMAN, 1, 2.3, 3.2, true, false, true, false),
                new Scenario("H mob behind the back (turns and hits)", Kind.HUMAN, 3, 1.8, 3.0, true, false, false, true),
                new Scenario("L spinner looking up, clicking", Kind.HUMAN, 0, 0, 0, false, true, false, false).lookUp(),
                new Scenario("L stares at the sky, walks and clicks", Kind.HUMAN, 0, 0, 0, false, true, false, false).lookUp().still(),
                new Scenario("H fallback: surrounded, flicks", Kind.HUMAN, 3, 2.0, 3.6, true, false, false, false).behind(),
                new Scenario("H fallback: spinner clicking the air", Kind.HUMAN, 0, 0, 0, false, true, false, false).behind(),
        };
        Scenario[] cheats = {
                new Scenario("C aura without rotations, 10 CPS", Kind.AURA_NOROT, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("C aura without rotations, cooldown 1.9", Kind.AURA_NOROT_COOLDOWN, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("C silent aura (rotation in the packet)", Kind.AURA_SILENT, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("C switch aura (alternates the targets)", Kind.AURA_SWITCH, 2, 2.3, 3.4, false, false, false, false),
                new Scenario("C smooth aura, 40 degrees per tick", Kind.AURA_SMOOTH, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("C aura with a 180-degree field of view", Kind.AURA_FOV, 1, 2.3, 3.4, false, false, false, false),
                new Scenario("C fallback: aura without rotations, 10 CPS", Kind.AURA_NOROT, 1, 2.3, 3.4, false, false, false, false).behind(),
                new Scenario("C fallback: silent aura", Kind.AURA_SILENT, 1, 2.3, 3.4, false, false, false, false).behind(),
        };

        System.out.println("bancoBot: " + perCase + " tests of " + TEST_TICKS / 20 + " s per scenario and network; bot "
                + ABOVE + " above the feet (fallback: " + RADIUS + " behind, " + HEIGHT + " up)");
        System.out.println();
        boolean ok = true;
        Random seeds = new Random(20260925L);
        System.out.printf("%-48s %-9s %7s %7s %6s %6s %6s %6s %6s%n", "scenario", "network", "SUSPECT", "DOUBT",
                "out", "empty", "covered", "n.j.", "air");
        for (Scenario s : humans) {
            for (Net n : nets) {
                Result r = run(s, n, perCase, seeds.nextLong());
                print(s, n, r);
                // "L": declared limits (looking at the sky and clicking
                // continuously): the only thing that counts is that it never ends up "out of the crosshair"
                boolean limit = s.name.startsWith("L");
                if (r.out > 0 || (!limit && r.suspect > 0)) {
                    ok = false;
                }
            }
        }
        System.out.println();
        for (Scenario s : cheats) {
            for (Net n : nets) {
                Result r = run(s, n, perCase, seeds.nextLong());
                print(s, n, r);
                // expected: all auras above 90%, except the one with the field
                // of view (the bot is behind the head) and the silent one under
                // a ceiling (in the fallback spot, hits into empty air do not count)
                boolean expected = s.kind != Kind.AURA_FOV && !(s.behind && s.kind == Kind.AURA_SILENT);
                if (expected && r.suspect < r.tests * 0.90) {
                    ok = false;
                }
            }
        }
        System.out.println();
        System.out.println(ok ? "BOT: ALL OK (humans never out of the crosshair, never SUSPECT outside the L limits; auras caught)"
                : "BOT: SOMETHING IS WRONG");
        if (!ok) {
            System.exit(1);
        }
    }

    static void print(Scenario s, Net n, Result r) {
        System.out.printf("%-48s %-9s %4d/%-4d %7d %6d %6d %6d %6d %6d%n", s.name, n.name, r.suspect, r.tests, r.doubt,
                r.out, r.empty, r.covered, r.unknown, r.air);
    }

    static Result run(Scenario s, Net net, int tests, long seed) {
        Random r = new Random(seed);
        Result result = new Result();
        for (int i = 0; i < tests; i++) {
            int[] counts = test(s, net, r);
            result.tests++;
            int level = AuraBotCheck.verdict(counts[0], AuraBotCheck.effectiveEmpty(counts[1], counts[4]));
            if (level == 2) {
                result.suspect++;
            } else if (level == 1) {
                result.doubt++;
            }
            result.out += counts[0];
            result.empty += counts[1];
            result.covered += counts[2];
            result.unknown += counts[3];
            result.air += counts[4];
        }
        return result;
    }

    /** One test. @return {out, empty, covered, not judgeable, swings at nothing}. */
    static int[] test(Scenario s, Net net, Random r) {
        // --- client state (the player) ---
        double px = 0.0;
        double py = 64.0;
        double pz = 0.0;
        double vx = 0.0;
        double vz = 0.0;
        double jumpY = 0.0;
        double jumpV = 0.0;
        float yaw = (float) (r.nextDouble() * 360.0 - 180.0);
        float pitch = (float) (r.nextDouble() * 20.0);
        float serverYaw = yaw;
        // like BotTest: rotation speed seen by the server (average)
        double yawRate = 0.0;
        float lastServerYaw = yaw;
        double velX = 0.0;
        double velZ = 0.0;
        double lastServerX = px;
        double lastServerZ = pz;
        boolean leadMove = !Boolean.getBoolean("bot.nolead");
        // the silent aura: the rotation sent to the server is not the camera
        float sentYaw = yaw;
        float sentPitch = pitch;
        double serverX = px;
        double serverY = py;
        double serverZ = pz;
        ArrayDeque<double[]> upMoves = new ArrayDeque<>();
        long lastUp = 0L;

        // --- opponents ---
        List<Enemy> enemies = new ArrayList<>();
        int count = s.spin ? 1 : s.enemies;
        for (int i = 0; i < count; i++) {
            Enemy e = new Enemy();
            e.dist = s.spin ? 7.0 + r.nextDouble() * 3.0 : s.enemyMin + r.nextDouble() * (s.enemyMax - s.enemyMin);
            // duel and auras: the opponent in front; surrounded: everywhere
            e.angle = s.surround ? r.nextDouble() * 360.0 : yaw + (r.nextDouble() - 0.5) * 60.0;
            e.spin = (r.nextBoolean() ? 1 : -1) * (1.0 + r.nextDouble() * 4.0);
            e.jumps = s.elevated;
            e.jumpPhase = r.nextDouble() * 20.0;
            place(e, px, py, pz);
            enemies.add(e);
        }
        int focus = 0;
        int focusTicks = 10 + r.nextInt(20);
        double aimHeight = 0.9 + r.nextDouble() * 0.7;
        double gain = 0.35 + r.nextDouble() * 0.35;
        double maxTurn = 50.0 + r.nextDouble() * 50.0;
        double spinRate = s.still ? r.nextGaussian() * 2.0 : (r.nextBoolean() ? 1 : -1) * (15.0 + r.nextDouble() * 50.0);
        double cps = 7.0 + r.nextDouble() * 6.0;

        // --- the bot (server) ---
        AuraBot bot = new AuraBot(1000, UUID.randomUUID(), "bot");
        Remote botView = new Remote();
        double angle = serverYaw + 180.0;

        int[] counts = new int[5];
        // like the check: swings, hits on real entities, hits on the bot
        int swings = 0;
        int realAttacks = 0;
        int botHits = 0;
        // whoever uses the aura also clicks on their own, now and then (from 0 to 3 per second)
        double ownCps = r.nextDouble() * 3.0;
        List<Attack> pendingAttacks = new ArrayList<>();
        int auraTimer = 0;
        int switchIndex = 0;
        float auraYaw = yaw;
        float auraPitch = pitch;
        int ping = net.rtt;

        for (int tick = 0; tick < TEST_TICKS; tick++) {
            long clientNow = tick * 50L;
            long serverNow = tick * 50L + 25L;

            // ================= SERVER (tick halfway between two client ticks) =========
            // client movements that arrived
            while (!upMoves.isEmpty() && upMoves.peekFirst()[0] <= serverNow) {
                double[] m = upMoves.pollFirst();
                serverX = m[1];
                serverY = m[2];
                serverZ = m[3];
                serverYaw = (float) m[4];
            }
            yawRate = yawRate * 0.5 + wrap(serverYaw - lastServerYaw) * 0.5;
            lastServerYaw = serverYaw;
            double wanted = AuraBot.leadYaw(serverYaw, yawRate, ping) + 180.0;
            // above the head it touches nobody: it goes straight where it must; the
            // fallback spot circles around without cutting through the middle
            angle = s.behind ? AuraBot.orbitStep(angle, wanted, ORBIT) : wanted;
            velX = velX * 0.5 + (serverX - lastServerX) * 0.5;
            velZ = velZ * 0.5 + (serverZ - lastServerZ) * 0.5;
            lastServerX = serverX;
            lastServerZ = serverZ;
            double[] lead = leadMove ? AuraBot.leadPosition(serverX, serverZ, velX, velZ, ping)
                    : new double[]{serverX, serverZ};
            double[] botPos = s.behind ? AuraBot.at(serverX, serverY, serverZ, angle, RADIUS, HEIGHT)
                    : AuraBot.at(lead[0], serverY, lead[1], angle, BACK, ABOVE);
            bot.recordSent(botPos[0], botPos[1], botPos[2], 0f, serverNow, !s.behind);
            botView.send(botPos[0], botPos[1], botPos[2], serverNow, net.leg(r));
            for (Enemy e : enemies) {
                e.angle += e.spin;
                if (e.jumps) {
                    e.jumpPhase += 1.0;
                }
                place(e, serverX, serverY, serverZ);
                e.view.send(e.x, e.y, e.z, serverNow, net.leg(r));
            }
            // hits that arrived: judged as in game, with the bot history
            // that the server has now and its ping window
            for (int i = 0; i < pendingAttacks.size(); i++) {
                Attack a = pendingAttacks.get(i);
                if (a.arrival <= serverNow) {
                    pendingAttacks.remove(i--);
                    judge(a, bot, enemies, ping, counts);
                }
            }

            // ================= CLIENT ==================================================
            botView.receive(clientNow);
            for (Enemy e : enemies) {
                e.view.receive(clientNow);
            }
            // view of this tick
            float prevYaw = yaw;
            if (s.spin && s.lookUp) {
                yaw += (float) (spinRate + r.nextGaussian() * 3.0);
                pitch = (float) Math.max(-85.0, Math.min(-40.0, (tick == 0 ? -60.0 : pitch) + r.nextGaussian() * 4.0));
            } else if (s.spin) {
                yaw += (float) (spinRate + r.nextGaussian() * 3.0);
                pitch = (float) Math.max(-30.0, Math.min(40.0, pitch + r.nextGaussian() * 2.0));
            } else if (!enemies.isEmpty()) {
                if (s.surround && --focusTicks <= 0) {
                    focus = r.nextInt(enemies.size());
                    focusTicks = 8 + r.nextInt(25);
                    aimHeight = 0.9 + r.nextDouble() * 0.7;
                }
                Enemy f = enemies.get(Math.min(focus, enemies.size() - 1));
                if (f.view.init) {
                    double[] dir = direction(px, py + jumpY + EYE, pz, f.view.x, f.view.y + aimHeight, f.view.z);
                    double dYaw = wrap(dir[0] - yaw);
                    double dPitch = dir[1] - pitch;
                    double stepYaw = clamp(dYaw * gain + r.nextGaussian() * 1.2, maxTurn);
                    double stepPitch = clamp(dPitch * gain + r.nextGaussian() * 0.6, maxTurn);
                    yaw += (float) stepYaw;
                    pitch = (float) Math.max(-90.0, Math.min(90.0, pitch + stepPitch));
                }
            }
            sentYaw = yaw;
            sentPitch = pitch;

            double eyeX = px;
            double eyeY = py + jumpY + EYE;
            double eyeZ = pz;
            boolean attackBot = false;

            if (!botView.init) {
                attackBot = false;
            } else if (s.kind == Kind.HUMAN) {
                // clicks at constant cps (also during flicks and into empty air)
                if (r.nextDouble() < cps / 20.0) {
                    swings++;
                    int picked = pick(eyeX, eyeY, eyeZ, yaw, pitch, botView, enemies);
                    attackBot = picked == 1;
                    if (picked == 2) {
                        realAttacks++;
                    }
                }
            } else {
                // its own clicks, with the real crosshair
                if (r.nextDouble() < ownCps / 20.0) {
                    swings++;
                    int picked = pick(eyeX, eyeY, eyeZ, yaw, pitch, botView, enemies);
                    attackBot = picked == 1;
                    if (picked == 2) {
                        realAttacks++;
                    }
                }
                // --- auras: closest target within reach (4.2), as the client sees it ---
                int interval = s.kind == Kind.AURA_NOROT_COOLDOWN ? 12 : 2;
                if (++auraTimer >= interval) {
                    auraTimer = 0;
                    List<Remote> candidates = new ArrayList<>();
                    candidates.add(botView);
                    for (Enemy e : enemies) {
                        if (e.view.init) {
                            candidates.add(e.view);
                        }
                    }
                    Remote target = null;
                    if (s.kind == Kind.AURA_SWITCH) {
                        switchIndex = (switchIndex + 1) % candidates.size();
                        target = within(candidates.get(switchIndex), eyeX, eyeY, eyeZ, 4.2) ? candidates.get(switchIndex) : null;
                    } else {
                        double best = 4.2;
                        for (Remote c : candidates) {
                            double d = centerDistance(c, eyeX, eyeY, eyeZ);
                            if (s.kind == Kind.AURA_FOV) {
                                double[] look = HitboxMath.look(yaw, pitch);
                                double dx = c.x - eyeX;
                                double dy = c.y + 0.9 - eyeY;
                                double dz = c.z - eyeZ;
                                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                                double cos = (look[0] * dx + look[1] * dy + look[2] * dz) / Math.max(1.0e-9, len);
                                if (cos < 0.0) {
                                    continue; // more than 90 degrees from the view
                                }
                            }
                            if (d < best) {
                                best = d;
                                target = c;
                            }
                        }
                    }
                    if (target != null && s.kind != Kind.AURA_SMOOTH) {
                        swings++;
                        if (target != botView) {
                            realAttacks++;
                        }
                    }
                    if (target != null) {
                        double[] dir = direction(eyeX, eyeY, eyeZ, target.x, target.y + 0.9, target.z);
                        if (s.kind == Kind.AURA_SILENT || s.kind == Kind.AURA_SWITCH) {
                            sentYaw = (float) dir[0];
                            sentPitch = (float) dir[1];
                            if (target == botView) {
                                attackBot = true;
                            }
                        } else if (s.kind == Kind.AURA_SMOOTH) {
                            auraYaw += (float) clamp(wrap(dir[0] - auraYaw), 40.0);
                            auraPitch += (float) clamp(dir[1] - auraPitch, 40.0);
                            sentYaw = auraYaw;
                            sentPitch = auraPitch;
                            // hits when ITS rotation is on the target
                            double[] look = HitboxMath.look(auraYaw, auraPitch);
                            double t = HitRaycast.rayBoxEntry(eyeX, eyeY, eyeZ, look[0], look[1], look[2], target.box());
                            if (t >= 0.0 && t <= 4.2) {
                                swings++;
                                if (target == botView) {
                                    attackBot = true;
                                } else {
                                    realAttacks++;
                                }
                            }
                        } else if (target == botView) {
                            attackBot = true; // no rotation: the camera stays where it is
                        }
                    }
                    if (s.kind != Kind.AURA_SMOOTH) {
                        auraYaw = sentYaw;
                        auraPitch = sentPitch;
                    }
                }
            }

            if (attackBot) {
                botHits++;
                // The hit goes out now (before the tick's movement, with the
                // tick-start position); the server judges it on arrival.
                // The client's view of the opponents is rebuilt by the entity
                // view (here: the real one, enlarged by 0.2).
                Attack a = new Attack();
                a.arrival = Math.max(lastUp, clientNow + net.leg(r));
                lastUp = a.arrival;
                a.x = px;
                a.y = py + jumpY;
                a.z = pz;
                a.yaw = sentYaw;
                a.pitch = sentPitch;
                for (Enemy e : enemies) {
                    if (e.view.init) {
                        a.clientView.add(AuraBotCheck.inflate(e.view.box(), 0.2));
                    }
                }
                pendingAttacks.add(a);
            }

            // client movement (random strafe, jumps), then packet
            vx = vx * 0.6 + (r.nextDouble() - 0.5) * 0.2;
            vz = vz * 0.6 + (r.nextDouble() - 0.5) * 0.2;
            double speed = Math.hypot(vx, vz);
            if (speed > 0.28) {
                vx *= 0.28 / speed;
                vz *= 0.28 / speed;
            }
            px += vx;
            pz += vz;
            if (jumpY <= 0.0 && r.nextDouble() < 0.05) {
                jumpV = 0.42;
            }
            jumpY += jumpV;
            jumpV = (jumpV - 0.08) * 0.98;
            if (jumpY <= 0.0) {
                jumpY = 0.0;
                jumpV = 0.0;
            }
            long up = Math.max(lastUp, clientNow + net.leg(r));
            lastUp = up;
            upMoves.addLast(new double[]{up, px, py + jumpY, pz, sentYaw});

            botView.lerp();
            for (Enemy e : enemies) {
                e.view.lerp();
            }
            // already certain: the test ends early (like BotTest)
            counts[4] = Math.max(0, swings - realAttacks - botHits);
            if (counts[0] >= 3 || AuraBotCheck.effectiveEmpty(counts[1], counts[4]) >= 5) {
                break;
            }
        }
        // end of the test: the hits still in transit are judged (endTest)
        for (Attack a : pendingAttacks) {
            judge(a, bot, enemies, ping, counts);
        }
        counts[4] = Math.max(0, swings - realAttacks - botHits);
        return counts;
    }

    /** A hit on the bot travelling to the server. */
    static final class Attack {
        long arrival;
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        final List<double[]> clientView = new ArrayList<>();
    }

    /** Like AuraBotCheck.onBotAttack + judge: the same boxes and the same window. */
    static void judge(Attack a, AuraBot bot, List<Enemy> enemies, int ping, int[] counts) {
        long from = a.arrival - AuraBotCheck.window(ping);
        List<double[]> botBoxes = bot.boxes(from, a.arrival);
        boolean overhead = bot.overheadOnly(from, a.arrival);
        List<double[]> others = new ArrayList<>(a.clientView);
        for (Enemy e : enemies) {
            others.add(AuraBotCheck.inflate(AuraBot.box(e.x, e.y, e.z), 0.6));
        }
        List<float[]> rotations = new ArrayList<>();
        rotations.add(new float[]{a.yaw, a.pitch});
        AuraBotCheck.Hit hit = AuraBotCheck.classify(a.x, a.y, a.z, rotations, botBoxes, others, overhead);
        counts[hit.ordinal()]++;
    }

    /** The vanilla client: the first entity on the ray, within reach. 0 nothing, 1 the bot, 2 an opponent. */
    static int pick(double ex, double ey, double ez, float yaw, float pitch, Remote bot, List<Enemy> enemies) {
        double[] look = HitboxMath.look(yaw, pitch);
        double best = REACH;
        int picked = 0;
        double t = HitRaycast.rayBoxEntry(ex, ey, ez, look[0], look[1], look[2], bot.box());
        if (t >= 0.0 && t <= best) {
            best = t;
            picked = 1;
        }
        for (Enemy e : enemies) {
            if (!e.view.init) {
                continue;
            }
            double te = HitRaycast.rayBoxEntry(ex, ey, ez, look[0], look[1], look[2], e.view.box());
            if (te >= 0.0 && te < best) {
                best = te;
                picked = 2;
            }
        }
        return picked;
    }

    static void place(Enemy e, double cx, double cy, double cz) {
        double rad = Math.toRadians(e.angle);
        e.x = cx - Math.sin(rad) * e.dist;
        e.z = cz + Math.cos(rad) * e.dist;
        e.y = cy + (e.jumps ? Math.max(0.0, Math.sin(e.jumpPhase * 0.3)) * 1.25 + 0.5 : 0.0);
    }

    static boolean within(Remote c, double ex, double ey, double ez, double range) {
        return centerDistance(c, ex, ey, ez) <= range;
    }

    static double centerDistance(Remote c, double ex, double ey, double ez) {
        double dx = c.x - ex;
        double dy = c.y + 0.9 - ey;
        double dz = c.z - ez;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** {yaw, pitch} to look from (ax, ay, az) toward (bx, by, bz). */
    static double[] direction(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = bx - ax;
        double dy = by - ay;
        double dz = bz - az;
        double yaw = Math.toDegrees(Math.atan2(-dx, dz));
        double pitch = -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
        return new double[]{yaw, pitch};
    }

    static double wrap(double d) {
        return AuraBot.wrap(d);
    }

    static double clamp(double v, double max) {
        return Math.max(-max, Math.min(max, v));
    }
}
