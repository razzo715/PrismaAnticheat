package sim;

import dev.prisma.ac.check.Check;
import dev.prisma.ac.check.combat.HitboxMath;
import dev.prisma.ac.data.MovementContext;
import dev.prisma.ac.data.PacketSignal;
import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.math.Vec2f;
import dev.prisma.ac.util.Clock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Bench for the TRIGGERBOT check: server, network and client simulated to the millisecond.
 *
 * <ul>
 *   <li><b>server</b>: every 50 ms it moves the opponent (strafing with changes of
 *       direction), sends a PING and, every 2 ticks as vanilla does for
 *       players, the relative movement; every 60 ticks an absolute
 *       sync. Outgoing packets pass through the check's view with the
 *       number of the last PING, as in the real plugin;</li>
 *   <li><b>network</b>: latency with jitter in both directions, order
 *       guaranteed (TCP);</li>
 *   <li><b>client</b>: ticks out of phase with the server, processes the packets
 *       that arrived, replies to the PINGs, interpolates the opponent in 3 steps like
 *       vanilla, aims like a human (tracking with an error that moves the
 *       crosshair in and out of the hitbox) and decides the click according to the
 *       profile: reactive human, anticipating human, triggerbot, triggerbot
 *       with a one-tick delay.</li>
 * </ul>
 * The aim is the same for all profiles: ONLY who presses the button changes.
 *
 * Only with {@code -Dtrigger.ray=fermo|corre|vicino|tutti} (the factory run does not change): a triggerbot written
 * from a description of the module ({@link Profile#RAY}, no client code), with three rhythms and
 * fake empty swings, standing still and with an attacker that runs; the hitbox verdict of the plugin's listener is
 * redone here on the hits.
 */
public final class TriggerSim {

    /** {@code RAY}: the triggerbot written from a description (opt-in runs only, never in the factory run). */
    enum Profile { HUMAN_REACTIVE, HUMAN_ANTICIPATE, HUMAN_MIXED, HUMAN_SKILLED, HUMAN_SPAM_NOCOOLDOWN, HUMAN_EXTREME, BOT, BOT_1TICK, BOT_RANDOM_3, BOT_NOCOOLDOWN, RAY }

    /** What lets the RAY triggerbot hit again after a hit. */
    enum Rhythm { CPS, DELAY, COOLDOWN }

    /**
     * The RAY triggerbot, written from a description of the module. It hits as soon as the ray from where the eyes will be
     * after this tick (the last movement again) is on the target within 3 blocks, the charge is at least 0.89 and the
     * rhythm allows it: no reaction time. Rhythms: 8 CPS (gaps of 125 +- 30 ms, between 70 and 300), a fixed delay
     * (uniform 150-200 ms) or the charge (uniform 90-120 % of the weapon's delay). Fake empty swings: after a hit,
     * with probability {@code fakeMiss}, one swing at a random tick of the next second; it does not reset the bot's
     * own charge. The 35 degree rule while running changes nothing with one opponent: a box the ray touches is
     * inside the cone anyway.
     */
    static final class RayTrigger {
        final Rhythm rhythm;
        final double fakeMiss;
        final boolean noCooldown;

        RayTrigger(Rhythm rhythm, double fakeMiss, boolean noCooldown) {
            this.rhythm = rhythm;
            this.fakeMiss = fakeMiss;
            this.noCooldown = noCooldown;
        }

        /** Ticks to wait after a hit before the next one may go. */
        double gapTicks(Random r, double attackSpeed) {
            switch (rhythm) {
                case CPS:
                    return Math.max(70.0, Math.min(300.0, 125.0 + r.nextGaussian() * 30.0)) / 50.0;
                case DELAY:
                    return (150.0 + r.nextDouble() * 50.0) / 50.0;
                default:
                    return (0.9 + r.nextDouble() * 0.3) * 20.0 / attackSpeed;
            }
        }
    }

    private static final int TARGET_ID = 42;
    /**
     * -Dtrigger.old=true: a 1.21.1 client (protocol 767): no tick end, and in a tick in which the rotation does not
     * change (the player stands still) no packet at all; the server closes the tick on each movement packet.
     */
    static final boolean OLD_CLIENT = Boolean.getBoolean("trigger.old");
    private static final double RANGE = 3.0;
    /** How fast the attacker and the opponent run in the running runs, blocks per tick. */
    private static final double RUN = 0.2;
    private static final double EYE = 1.62;

    /** A packet in transit. */
    private static final class Packet {
        final long arrival;
        final Runnable action;

        Packet(long arrival, Runnable action) {
            this.arrival = arrival;
            this.action = action;
        }
    }

    // ---- results of a run ----
    static final class Result {
        int flags;
        int instant;
        int late;
        int ignored;
        int nearMisses;
        int attacks;
        int swingsMissed;
        /** Ticks the client had the crosshair ON the hitbox but the check's view said "clearly out". */
        int modelErrors;
        int modelTicks;
        /** Ticks with the crosshair on target for the client but NOT "on target" (margin 0.03) for the check. */
        int modelMissOn;
        // opt-in runs
        int hitboxFlags;
        int droppedFlags;
        /** Hits sent while the ray from the eyes of now was still off the target (the next-tick ray was on). */
        int earlyAttacks;
        int fakeSwings;
        int hitboxJudged;
        /** Hits the listener's hitbox verdict sees more than 0.08 outside the box (maxMiss). */
        int hitboxOver;
    }

    /** For the analysis: {histogram of the delays, flags, nearby swings}. */
    static Object[] runData(Profile profile, long seed, int seconds, int latencyMs, int jitterMs) {
        Result r = run(profile, seed, seconds, latencyMs, jitterMs);
        return new Object[]{lastHistogram, r.flags, lastNearMisses};
    }

    static int[] lastHistogram = new int[12];
    static boolean DEBUG = false;
    static int debugPrinted;
    static final java.util.LinkedList<String> HIST = new java.util.LinkedList<>();
    static int lastNearMisses;

    public static Result run(Profile profile, long seed, int seconds, int latencyMs, int jitterMs) {
        return run(profile, null, false, 0.0, seed, seconds, latencyMs, jitterMs);
    }

    /**
     * {@code rayBot} is the triggerbot that clicks for {@link Profile#RAY} (null for the other profiles);
     * {@code running}: the attacker runs along z ({@link #RUN} blocks per tick, plus a strafe of 0.1-0.2 that changes
     * side, within a block of the line) and the opponent runs ahead as fast, drawn as far as when standing still,
     * with its own strafe; {@code closer}: how much closer than that it is drawn. With {@code rayBot} null and
     * {@code running} false it is the factory run, with the same random numbers.
     */
    static Result run(Profile profile, RayTrigger rayBot, boolean running, double closer, long seed, int seconds, int latencyMs,
                      int jitterMs) {
        Random rnd = new Random(seed);
        List<String> flags = new ArrayList<>();
        final int[] others = new int[2];
        Check.testSink = (check, info) -> {
            if (check.getName().equals("triggerbot")) {
                flags.add(info);
            } else if (check.getName().equals("hitbox")) {
                others[0]++;
            } else if (check.getName().equals("droppedattack")) {
                others[1]++;
            }
        };
        // the listener's hitbox verdict, 1.21.2+ clients only (as in the plugin)
        final boolean judgeHitbox = (rayBot != null || running) && !OLD_CLIENT;
        PlayerData data = new PlayerData(new UUID(9L, seed), "trig");
        data.setEntityId(7);
        if (OLD_CLIENT) {
            data.setClientProtocol(767);
        }
        float[] lastSent = {Float.NaN, Float.NaN};
        MovementContext ctx = data.getContext();
        ctx.attributesKnown = true;
        ctx.attrEntityRange = RANGE;
        boolean noCooldown = profile == Profile.RAY ? rayBot.noCooldown
                : profile == Profile.HUMAN_SPAM_NOCOOLDOWN || profile == Profile.BOT_NOCOOLDOWN;
        // sword: 12.5 ticks of charge; "1.8" server without cooldown: speed 1024
        ctx.attrAttackSpeed = noCooldown ? 1024.0 : 1.6;
        final int cooldown = noCooldown ? 1 : 13;
        long nextSpam = 0;
        Result result = new Result();

        long now = 1_000_000L;
        Clock.set(now);

        // ---- server state ----
        double tx = 0.0;
        double tz = 2.6;
        double ty = 64.0;
        double vx = 0.24;
        int dirTicks = 8;
        long serverTick = 0;
        long pingSeq = 0;
        double sentX = tx;
        double sentY = ty;
        double sentZ = tz;

        // ---- network ----
        ArrayDeque<Packet> down = new ArrayDeque<>();   // server -> client
        ArrayDeque<Packet> up = new ArrayDeque<>();     // client -> server
        long[] lastDown = {0L};
        long[] lastUp = {0L};

        // ---- client state ----
        final double[] disp = {tx, ty, tz};          // displayed position
        final double[] lerpT = {tx, ty, tz};
        final int[] steps = {0};
        final double[] base = {tx, ty, tz};
        final List<Long> pongs = new ArrayList<>();
        long clientPhase = 7 + rnd.nextInt(40);
        long nextClientTick = now + clientPhase;
        long nextServerTick = now;
        long end = now + seconds * 1000L;

        float yaw = 0f;
        float pitch = 10f;
        double aimErr = 0.0;
        double aimErrVel = 0.0;
        long clientTickNo = 0;
        long lastClickTick = -100;
        boolean wasOn = false;
        long entryTick = -1;
        long scheduledClick = -1;
        boolean skipThis = false;
        boolean firstMove = true;
        int botRandomDelay = 0;
        // the attacker (position at the tick start and last movement) and the RAY triggerbot,
        // with random numbers of their own
        double atkX = 0.0;
        double atkZ = 0.0;
        double atkVx = 0.0;
        double atkVz = 0.0;
        double strafeA = 0.0;
        int strafeTicksA = 0;
        Random rndA = new Random(seed * 31L + 204L);
        Random rndD = new Random(seed * 37L + 204L);
        long lastAttackTick = -100;
        double nextGap = 0.0;
        long fakeAt = -1;

        // spawn: the server sends it as the very first thing
        long seqAtSpawn = pingSeq;
        Bersaglio.spawn(data.getEntityView(), TARGET_ID, tx, ty, tz, seqAtSpawn);
        final double sx = tx;
        final double sy = ty;
        final double sz = tz;
        enqueue(down, lastDown, now + latencyMs, () -> {
            disp[0] = sx; disp[1] = sy; disp[2] = sz;
            lerpT[0] = sx; lerpT[1] = sy; lerpT[2] = sz;
            base[0] = sx; base[1] = sy; base[2] = sz;
            steps[0] = 0;
        });
        // a first "opening" hit so that the check only looks during combat
        {
            final long at = now + 5;
            enqueue(up, lastUp, at + latencyMs, () -> {
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET_ID));
                data.handleAttack(TARGET_ID);
                data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
            });
        }

        while (now < end) {
            // Packets toward the client are processed by the client on its ticks:
            // here only the ticks and the arrivals at the server matter.
            long next = Math.min(nextServerTick, nextClientTick);
            if (!up.isEmpty()) {
                next = Math.min(next, up.peekFirst().arrival);
            }
            now = next;
            Clock.set(now);

            // packets arriving at the server
            while (!up.isEmpty() && up.peekFirst().arrival <= now) {
                up.pollFirst().action.run();
            }

            if (now == nextServerTick) {
                // ---- server tick ----
                serverTick++;
                if (--dirTicks <= 0) {
                    vx = (rnd.nextBoolean() ? 1 : -1) * (0.15 + rnd.nextDouble() * 0.13);
                    dirTicks = 4 + rnd.nextInt(16);
                }
                tx += vx;
                if (Math.abs(tx) > 2.5) {
                    vx = -vx;
                    tx += 2 * vx;
                }
                tz = 2.6 + 0.3 * Math.sin(serverTick / 23.0);
                double px = tx;
                double pz = tz;
                if (running) {
                    // the opponent runs ahead along z as fast as the attacker, ahead also by the delay of
                    // the network and of the interpolation, so that the client draws it as far as when standing still
                    pz = tz - closer + RUN * (serverTick + (latencyMs + jitterMs / 2.0 + 125.0) / 50.0);
                }
                // PING (the check assigns the sequence on send)
                final long seq = ++pingSeq;
                enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> pongs.add(seq));
                // tracker movement: every 2 ticks, sync every 60
                if (serverTick % 60 == 0) {
                    final double ax = px;
                    final double ay = ty;
                    final double az = pz;
                    sentX = px;
                    sentY = ty;
                    sentZ = pz;
                    data.getEntityView().onAbsolute(TARGET_ID, ax, ay, az, pingSeq, false);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] = ax; base[1] = ay; base[2] = az;
                        lerpT[0] = ax; lerpT[1] = ay; lerpT[2] = az;
                        steps[0] = 3;
                    });
                } else if (serverTick % 2 == 0) {
                    // delta quantized to 1/4096 like vanilla
                    final double dx = Math.round((px - sentX) * 4096.0) / 4096.0;
                    final double dy = Math.round((ty - sentY) * 4096.0) / 4096.0;
                    final double dz = Math.round((pz - sentZ) * 4096.0) / 4096.0;
                    sentX += dx;
                    sentY += dy;
                    sentZ += dz;
                    data.getEntityView().onRelativeMove(TARGET_ID, dx, dy, dz, pingSeq);
                    enqueue(down, lastDown, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                        base[0] += dx; base[1] += dy; base[2] += dz;
                        lerpT[0] = base[0]; lerpT[1] = base[1]; lerpT[2] = base[2];
                        steps[0] = 3;
                    });
                }
                nextServerTick += 50;
            }

            if (now == nextClientTick) {
                // ---- client tick ----
                clientTickNo++;
                while (!down.isEmpty() && down.peekFirst().arrival <= now) {
                    down.pollFirst().action.run();
                }
                // PONGs of the PINGs just processed, in order
                List<Long> acks = new ArrayList<>(pongs);
                pongs.clear();

                // aim: tracks the DISPLAYED position with an oscillating error
                double cx = disp[0];
                double cz = disp[2];
                if (running) {
                    cx -= atkX;
                    cz -= atkZ;
                }
                double wantYaw = Math.toDegrees(Math.atan2(-(cx - 0.0), cz - 0.0));
                double dist = Math.hypot(cx, cz);
                double halfWidthDeg = Math.toDegrees(Math.atan2(0.3, dist));
                // error: damped spring pushed at random, every so often a mouse flick
                aimErrVel += -0.12 * aimErr - 0.25 * aimErrVel + rnd.nextGaussian() * halfWidthDeg * 0.35;
                if (rnd.nextDouble() < 0.04) {
                    aimErrVel += (rnd.nextBoolean() ? 1 : -1) * halfWidthDeg * (1.5 + rnd.nextDouble() * 2);
                }
                aimErr += aimErrVel;
                float newYaw = (float) (wantYaw + aimErr);
                // mouse quantization (sensitivity 100%)
                float quantum = 0.15f * 1.2f * 1.2f * 1.2f * 8f * 0.15f;
                newYaw = Math.round(newYaw / quantum) * quantum;
                yaw = newYaw;
                double pitchWant = Math.toDegrees(Math.atan2(EYE - 0.9, dist));
                pitch = (float) (Math.round(pitchWant / quantum) * quantum);

                // client pick: with the position displayed NOW (before the step)
                boolean on = rayHits(atkX, 64.0 + EYE, atkZ, yaw, pitch,
                        new double[]{disp[0] - 0.3, disp[1], disp[2] - 0.3, disp[0] + 0.3, disp[1] + 1.8, disp[2] + 0.3});
                boolean charged = clientTickNo - lastClickTick >= cooldown;
                boolean attack = false;
                boolean swing = false;
                if (on && !wasOn) {
                    entryTick = clientTickNo;
                    skipThis = rnd.nextDouble() < 0.1;
                    botRandomDelay = rnd.nextInt(4);
                    scheduledClick = -1;
                    if (charged) {
                        switch (profile) {
                            case HUMAN_REACTIVE:
                                scheduledClick = clientTickNo + reactionTicks(rnd, 230, 50);
                                break;
                            case HUMAN_SKILLED:
                                scheduledClick = clientTickNo + reactionTicks(rnd, 160, 30);
                                break;
                            case HUMAN_EXTREME:
                                scheduledClick = clientTickNo + reactionTicks(rnd, 150, 20);
                                break;
                            default:
                                break;
                        }
                    }
                }
                switch (profile) {
                    case HUMAN_SPAM_NOCOOLDOWN:
                        // 7-10 CPS in bursts, whatever is under the crosshair
                        if (clientTickNo >= nextSpam) {
                            if (on) {
                                attack = true;
                            } else {
                                swing = true;
                            }
                            nextSpam = clientTickNo + 2 + (rnd.nextDouble() < 0.3 ? 1 : 0);
                        }
                        break;
                    case BOT_NOCOOLDOWN:
                        // hits every 2 ticks as long as the crosshair is on target (10 CPS)
                        attack = on && clientTickNo - lastClickTick >= 2;
                        break;
                    case BOT:
                        attack = on && charged;
                        break;
                    case BOT_1TICK:
                        attack = on && charged && clientTickNo - entryTick >= 1;
                        break;
                    case BOT_RANDOM_3:
                        attack = on && charged && clientTickNo - entryTick >= botRandomDelay;
                        break;
                    case HUMAN_EXTREME:
                        // Champion reflexes and perfect self-control: clicks
                        // ONLY if at the moment of the click the crosshair is still on target,
                        // never lets an opportunity go by, never a swing at the air.
                        if (scheduledClick == clientTickNo && on) {
                            attack = true;
                        }
                        break;
                    case HUMAN_REACTIVE:
                    case HUMAN_SKILLED:
                        if (scheduledClick == clientTickNo && !skipThis) {
                            if (on) {
                                attack = true;
                            } else {
                                swing = true;
                            }
                        }
                        // charge ready with the crosshair already on target: clicks in rhythm
                        if (!attack && !swing && on && charged
                                && clientTickNo - lastClickTick == 13 + rnd.nextInt(3)) {
                            attack = true;
                        }
                        break;
                    case HUMAN_ANTICIPATE:
                    case HUMAN_MIXED: {
                        // Anticipates: estimates when the crosshair will arrive and clicks then,
                        // with an error of +/- 60 ms. If it clicks too early: swing at the air.
                        boolean anticipating = profile == Profile.HUMAN_ANTICIPATE || rnd.nextDouble() < 0.5;
                        if (charged && !on && anticipating) {
                            double margin = angularMissDeg(yaw,
                                    running ? new double[]{disp[0] - atkX, disp[1], disp[2] - atkZ} : disp) ;
                            double closing = Math.abs(aimErrVel) + 0.01;
                            double ticksToEntry = margin / closing;
                            if (ticksToEntry < 1.5 && rnd.nextDouble() < 0.5) {
                                double err = rnd.nextGaussian() * 1.2; // ~60 ms
                                long when = clientTickNo + Math.round(ticksToEntry + err);
                                if (when <= clientTickNo) {
                                    swing = !skipThis;
                                } else {
                                    scheduledClick = when;
                                }
                            }
                        }
                        if (on && !wasOn && charged && scheduledClick < clientTickNo) {
                            scheduledClick = clientTickNo + reactionTicks(rnd, 220, 50);
                        }
                        if (scheduledClick == clientTickNo && !skipThis && !swing) {
                            if (on) {
                                attack = true;
                            } else {
                                swing = true;
                            }
                        }
                        break;
                    }
                    case RAY: {
                        // the ray from where the eyes will be after this tick
                        boolean onNext = rayHits(atkX + atkVx, 64.0 + EYE, atkZ + atkVz, yaw, pitch,
                                new double[]{disp[0] - 0.3, disp[1], disp[2] - 0.3, disp[0] + 0.3, disp[1] + 1.8, disp[2] + 0.3});
                        long since = clientTickNo - lastAttackTick;
                        double charge = Math.min(1.0, (since + 0.5) / (20.0 / ctx.attrAttackSpeed));
                        if (onNext && charge >= 0.89 && since >= nextGap) {
                            attack = true;
                            if (!on) {
                                result.earlyAttacks++;
                            }
                            lastAttackTick = clientTickNo;
                            nextGap = rayBot.gapTicks(rndD, ctx.attrAttackSpeed);
                            fakeAt = rndD.nextDouble() < rayBot.fakeMiss ? clientTickNo + 1 + rndD.nextInt(20) : -1;
                        } else if (clientTickNo == fakeAt) {
                            swing = true;
                            result.fakeSwings++;
                            fakeAt = -1;
                        }
                        break;
                    }
                    default:
                        break;
                }
                if (attack || swing) {
                    lastClickTick = clientTickNo;
                    scheduledClick = -1;
                }
                if (attack) {
                    result.attacks++;
                } else if (swing) {
                    result.swingsMissed++;
                }
                wasOn = on;
                // the hit started from the tick start; then the attacker runs on, strafing
                final double eyeX0 = atkX;
                final double eyeZ0 = atkZ;
                if (running) {
                    if (--strafeTicksA <= 0) {
                        strafeA = (rndA.nextBoolean() ? 1 : -1) * (0.1 + rndA.nextDouble() * 0.1);
                        strafeTicksA = 4 + rndA.nextInt(16);
                    }
                    if (Math.abs(atkX + strafeA) > 1.0) {
                        strafeA = -strafeA;
                    }
                    atkVx = strafeA;
                    atkVz = RUN;
                    atkX += atkVx;
                    atkZ += atkVz;
                }
                final double newX = atkX;
                final double newZ = atkZ;

                // what reaches the server, in order: PONG, hit, swing, movement, tick end
                final float sendYaw = yaw;
                final float sendPitch = pitch;
                final boolean sendAttack = attack;
                final boolean sendSwing = attack || swing;
                final boolean sendFirst = firstMove;
                final boolean trueOn = on;
                final double[] trueDisp = disp.clone();
                final long ctick = clientTickNo;
                final int stepsLeft = steps[0];
                final double[] trueTarget = lerpT.clone();
                // 1.21.1: a packet only if the rotation changed (the player does not move)
                final boolean sendMove = running || !OLD_CLIENT || sendFirst || sendYaw != lastSent[0] || sendPitch != lastSent[1];
                if (sendMove) {
                    lastSent[0] = sendYaw;
                    lastSent[1] = sendPitch;
                }
                firstMove = false;
                enqueue(up, lastUp, now + latencyMs + rnd.nextInt(jitterMs + 1), () -> {
                    for (long a : acks) {
                        data.getEntityView().onAck(a);
                    }
                    if (sendAttack) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.ATTACK, TARGET_ID));
                        data.handleAttack(TARGET_ID);
                    }
                    if (sendSwing) {
                        data.handlePacketSignal(new PacketSignal(PacketSignal.Type.SWING, 0));
                    }
                    if (!sendMove) {
                        return; // 1.21.1 standing still: nothing closes this tick
                    }
                    data.handlePacketSignal(new PacketSignal(PacketSignal.Type.MOVE, 0));
                    if (running) {
                        data.handleMovement(64.0, newX, newZ, true);
                    } else if (sendFirst) {
                        data.handleMovement(64.0, 0.0, 0.0, true);
                    }
                    data.handleRotation(new Vec2f(sendYaw, sendPitch));
                    // model check: the client was on target, did the check say "clearly out"?
                    // 1.21.1: only the ticks the check judges (surely one tick, replica back in step)
                    if (trueOn && (!OLD_CLIENT || data.isTickViewSettled())) {
                        result.modelTicks++;
                        if (modelSaysClearlyOff(data, eyeX0, eyeZ0, sendYaw, sendPitch)) {
                            result.modelErrors++;
                        }
                        if (!modelSaysOn(data, eyeX0, eyeZ0, sendYaw, sendPitch)) {
                            result.modelMissOn++;
                            if (DEBUG && debugPrinted < 6) {
                                debugPrinted++;
                                StringBuilder sb = new StringBuilder("MISS tick " + ctick + " true x=" + String.format("%.3f", trueDisp[0])
                                        + " target=" + String.format("%.3f", trueTarget[0]) + " steps=" + stepsLeft + " | cand x:");
                                for (double[] b : data.getEntityView().candidates().get(TARGET_ID)) {
                                    sb.append(String.format(" %.3f", (b[0] + b[3]) / 2));
                                }
                                sb.append(" | yaw=" + sendYaw + " hist=" + String.join(",", HIST));
                                System.out.println(sb);
                            }
                        }
                    }
                    if (judgeHitbox && sendAttack) {
                        judgeHitbox(data, eyeX0, eyeZ0, sendYaw, sendPitch, result);
                    }
                    if (OLD_CLIENT) {
                        data.onPacketMove();
                    } else {
                        data.onTickEnd();
                    }
                });

                if (DEBUG) {
                    HIST.addLast(String.format("%d:%.3f", clientTickNo, disp[0]));
                    while (HIST.size() > 6) {
                        HIST.removeFirst();
                    }
                }
                // client interpolation step (after the pick)
                if (steps[0] > 0) {
                    disp[0] += (lerpT[0] - disp[0]) / steps[0];
                    disp[1] += (lerpT[1] - disp[1]) / steps[0];
                    disp[2] += (lerpT[2] - disp[2]) / steps[0];
                    steps[0]--;
                }
                nextClientTick += 50;
            }
        }
        int[] sample = data.getTriggerBotCheck().getSample();
        lastHistogram = data.getTriggerBotCheck().getHistogram();
        lastNearMisses = data.getTriggerBotCheck().getNearMissTotal();
        result.flags = flags.size();
        result.instant = sample[0];
        result.late = sample[1];
        result.ignored = sample[2];
        result.nearMisses = sample[3];
        result.hitboxFlags = others[0];
        result.droppedFlags = others[1];
        Check.testSink = null;
        return result;
    }

    /**
     * The hitbox verdict of the plugin's listener (WorldListener): the view of the hit's tick, from the
     * position the hit started from, against the boxes the client could draw, margin 0.03; here the boxes are the
     * candidates of the triggerbot's view.
     */
    private static void judgeHitbox(PlayerData data, double x, double z, float yaw, float pitch, Result result) {
        List<double[]> boxes = data.getEntityView().candidates().get(TARGET_ID);
        if (boxes == null || boxes.isEmpty()) {
            return;
        }
        double[] look = HitboxMath.look(yaw, pitch);
        double miss = Double.MAX_VALUE;
        for (double[] b : boxes) {
            miss = Math.min(miss, HitboxMath.miss(x, 64.0 + EYE, z, look[0], look[1], look[2], b, 0.03, 7.0));
        }
        double exact = miss + 0.03;
        if (miss <= 0.0) {
            exact = Double.MAX_VALUE;
            for (double[] b : boxes) {
                exact = Math.min(exact, HitboxMath.miss(x, 64.0 + EYE, z, look[0], look[1], look[2], b, 0.0, 7.0));
            }
        }
        result.hitboxJudged++;
        if (miss > 0.08) {
            result.hitboxOver++;
        }
        data.getHitboxCheck().judge(miss, exact);
    }

    private static long reactionTicks(Random rnd, double meanMs, double sdMs) {
        double ms = Math.max(110.0, Math.min(450.0, meanMs + rnd.nextGaussian() * sdMs));
        return Math.max(1L, Math.round(ms / 50.0));
    }

    private static void enqueue(ArrayDeque<Packet> queue, long[] last, long arrival, Runnable action) {
        long at = Math.max(arrival, last[0]);
        last[0] = at;
        queue.addLast(new Packet(at, action));
    }

    /** Angle (degrees) between the look and the nearest edge of the hitbox, horizontally. */
    private static double angularMissDeg(float yaw, double[] disp) {
        double center = Math.toDegrees(Math.atan2(-disp[0], disp[2]));
        double dist = Math.hypot(disp[0], disp[2]);
        double half = Math.toDegrees(Math.atan2(0.3, dist));
        double diff = Math.abs(wrap(yaw - center));
        return Math.max(0.0, diff - half);
    }

    private static double wrap(double deg) {
        deg %= 360.0;
        if (deg >= 180.0) {
            deg -= 360.0;
        }
        if (deg < -180.0) {
            deg += 360.0;
        }
        return deg;
    }

    private static boolean rayHits(double ox, double oy, double oz, float yaw, float pitch, double[] b) {
        double rad = Math.toRadians(yaw);
        double prad = Math.toRadians(pitch);
        double dx = -Math.sin(rad) * Math.cos(prad);
        double dy = -Math.sin(prad);
        double dz = Math.cos(rad) * Math.cos(prad);
        double tMin = 0.0;
        double tMax = RANGE;
        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(d[axis]) < 1e-9) {
                if (o[axis] < b[axis] || o[axis] > b[axis + 3]) {
                    return false;
                }
                continue;
            }
            double t1 = (b[axis] - o[axis]) / d[axis];
            double t2 = (b[axis + 3] - o[axis]) / d[axis];
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return false;
            }
        }
        return true;
    }

    /** Does the check's view say "on target" (margin 0.03) for at least one candidate? */
    private static boolean modelSaysOn(PlayerData data, double x, double z, float yaw, float pitch) {
        java.util.List<double[]> boxes = data.getEntityView().candidates().get(TARGET_ID);
        if (boxes == null) {
            return true;
        }
        for (double[] b : boxes) {
            double[] grown = {b[0] - 0.03, b[1] - 0.03, b[2] - 0.03, b[3] + 0.03, b[4] + 0.03, b[5] + 0.03};
            if (rayHits(x, 64.0 + EYE, z, yaw, pitch, grown)) {
                return true;
            }
        }
        return false;
    }

    /** Does the check's view say "clearly out" (0.1) for all the candidates? */
    private static boolean modelSaysClearlyOff(PlayerData data, double x, double z, float yaw, float pitch) {
        java.util.List<double[]> boxes = data.getEntityView().candidates().get(TARGET_ID);
        if (boxes == null) {
            return false;
        }
        for (double[] b : boxes) {
            double[] grown = {b[0] - 0.1, b[1] - 0.1, b[2] - 0.1, b[3] + 0.1, b[4] + 0.1, b[5] + 0.1};
            if (rayHits(x, 64.0 + EYE, z, yaw, pitch, grown)) {
                return false;
            }
        }
        return true;
    }

    // =====================================================================

    /** For Units: returns the number of errors. */
    public static int verify(boolean verbose) {
        int failures = 0;
        int[][] nets = {{15, 2}, {60, 20}, {120, 40}, {300, 150}};
        Profile[] humans = {Profile.HUMAN_REACTIVE, Profile.HUMAN_SKILLED, Profile.HUMAN_ANTICIPATE,
                Profile.HUMAN_MIXED, Profile.HUMAN_SPAM_NOCOOLDOWN, Profile.HUMAN_EXTREME};
        int seeds = 10;
        int seconds = 300;
        System.out.println();
        System.out.println("TRIGGERBOT - " + seeds + " sessions of " + seconds + " s per profile and network (ms, one way)");
        System.out.println("model.err: ticks with the crosshair on target for the client but \"clearly out\" / \"not on\""
                + " for the check, over all the ticks with the crosshair on target. They must be 0.");
        System.out.printf("%-6s %-21s %-8s %5s %7s %7s %s%n", "", "profile", "network", "flags", "hits", "empty", "model.err");
        for (Profile p : Profile.values()) {
            if (p == Profile.RAY) {
                continue; // opt-in runs only
            }
            for (int[] net : nets) {
                int flags = 0;
                int attacks = 0;
                int swings = 0;
                int modelErrors = 0;
                int modelTicks = 0;
                int modelMissOn = 0;
                int sessionsFlagged = 0;
                for (int s = 0; s < seeds; s++) {
                    Result r = run(p, 1000L * s + net[0], seconds, net[0], net[1]);
                    flags += r.flags;
                    attacks += r.attacks;
                    swings += r.swingsMissed;
                    modelErrors += r.modelErrors;
                    modelTicks += r.modelTicks;
                    modelMissOn += r.modelMissOn;
                    if (r.flags > 0) {
                        sessionsFlagged++;
                    }
                }
                boolean human = java.util.Arrays.asList(humans).contains(p);
                // 1.21.1 standing still: with jitter over 20 ms no window is surely one tick, nothing is judged
                boolean required = (p == Profile.BOT || p == Profile.BOT_NOCOOLDOWN) && (!OLD_CLIENT || net[1] <= 20);
                boolean ok;
                if (human) {
                    ok = flags == 0;
                } else if (required) {
                    // 5 minutes of combat: caught in (almost) every session
                    ok = sessionsFlagged >= seeds - 1;
                } else {
                    ok = true; // delay of 1 or random: documented as not always caught
                }
                ok = ok && modelErrors == 0 && modelMissOn <= modelTicks / 10000;
                if (!ok) {
                    failures++;
                }
                System.out.printf("%-6s %-21s %-8s %5d %7d %7d %4d %4d /%-6d %s%n", ok ? "OK" : "ERROR", p,
                        net[0] + "+-" + net[1], flags, attacks, swings, modelErrors, modelMissOn, modelTicks,
                        human ? "(human: 0 flags expected)"
                                : required ? "(" + sessionsFlagged + "/" + seeds + " sessions caught)"
                                : "(" + sessionsFlagged + "/" + seeds + " sessions caught, not required)");
            }
        }
        return failures;
    }

    /**
     * {@code -Dtrigger.ray=fermo|corre|vicino|tutti}: the RAY triggerbot against the factory
     * humans and the factory triggerbot, with the same aim, network and seeds as the factory run; standing still,
     * running, and running with the opponent drawn 0.8 blocks closer ({@code vicino}: running at the edge of the reach
     * the candidate positions spread along the run and few opportunities stay judged); on a sword and on a server
     * without cooldown. Sums over 10 sessions of 300 s on each of the 4 networks. Numbers only: nothing here is a
     * requirement yet.
     */
    static void rayRuns(String which) {
        int[][] nets = {{15, 2}, {60, 20}, {120, 40}, {300, 150}};
        int seeds = Integer.getInteger("trigger.ray.semi", 10);
        int seconds = 300;
        double[] fakes = {0.0, 0.1, 0.2, 0.3};
        System.out.println("RAY TRIGGERBOT - " + seeds + " sessions of " + seconds + " s per network (4 networks), sums"
                + (OLD_CLIENT ? ", client 1.21.1" : ", client 1.21.2+"));
        System.out.println("catch: sessions with a triggerbot flag; inst./late/ignored: the opportunities; near: empty swings"
                + " near the box; early: hits with the current ray still out; hitbox: flags, sessions caught, hits over 0.08"
                + " of those judged; dropped: droppedattack flags");
        System.out.printf("%-6s %-8s %-24s %5s %5s %6s %7s %8s %6s %6s %6s %5s %5s %18s %7s%n", "scene", "server", "who",
                "catch", "flags", "inst.", "late", "ignored", "near", "hits", "empty", "fake", "early", "hitbox",
                "dropped");
        for (String scene : new String[]{"fermo", "corre", "vicino"}) {
            if (!which.equals("tutti") && !which.equals(scene)) {
                continue;
            }
            boolean running = !scene.equals("fermo");
            double closer = scene.equals("vicino") ? 0.8 : 0.0;
            for (boolean noCd : new boolean[]{false, true}) {
                List<Object[]> rows = new ArrayList<>();
                Profile[] refs = noCd ? new Profile[]{Profile.HUMAN_SPAM_NOCOOLDOWN, Profile.BOT_NOCOOLDOWN}
                        : new Profile[]{Profile.HUMAN_REACTIVE, Profile.HUMAN_SKILLED, Profile.HUMAN_ANTICIPATE,
                        Profile.HUMAN_MIXED, Profile.HUMAN_EXTREME, Profile.BOT};
                for (Profile p : refs) {
                    rows.add(new Object[]{p.name(), p, null});
                }
                for (Rhythm r : Rhythm.values()) {
                    for (double f : fakes) {
                        String label = "RAY " + (r == Rhythm.CPS ? "cps 8" : r == Rhythm.DELAY ? "fixed 150-200"
                                : "charge 90-120") + " " + Math.round(f * 100) + "%";
                        rows.add(new Object[]{label, Profile.RAY, new RayTrigger(r, f, noCd)});
                    }
                }
                for (Object[] row : rows) {
                    int caught = 0, flags = 0, instant = 0, late = 0, ignored = 0, near = 0, attacks = 0, empty = 0;
                    int fake = 0, early = 0, hb = 0, hbCaught = 0, hbOver = 0, hbJudged = 0, dropped = 0;
                    for (int[] net : nets) {
                        for (int s = 0; s < seeds; s++) {
                            Result r = run((Profile) row[1], (RayTrigger) row[2], running, closer, 1000L * s + net[0],
                                    seconds, net[0], net[1]);
                            if (r.flags > 0) {
                                caught++;
                            }
                            flags += r.flags;
                            for (int i = 0; i < lastHistogram.length; i++) {
                                if (i == lastHistogram.length - 1) {
                                    ignored += lastHistogram[i];
                                } else if (i <= 2) {
                                    instant += lastHistogram[i];
                                } else {
                                    late += lastHistogram[i];
                                }
                            }
                            near += lastNearMisses;
                            attacks += r.attacks;
                            empty += r.swingsMissed;
                            fake += r.fakeSwings;
                            early += r.earlyAttacks;
                            hb += r.hitboxFlags;
                            if (r.hitboxFlags > 0) {
                                hbCaught++;
                            }
                            hbOver += r.hitboxOver;
                            hbJudged += r.hitboxJudged;
                            dropped += r.droppedFlags;
                        }
                    }
                    int sessions = nets.length * seeds;
                    System.out.printf("%-6s %-8s %-24s %2d/%-2d %5d %6d %7d %8d %6d %6d %6d %5d %5d %4d %2d/%-2d %4d/%-5d %7d%n",
                            scene, noCd ? "no cd" : "sword", row[0], caught, sessions, flags,
                            instant, late, ignored, near, attacks, empty, fake, early, hb, hbCaught, sessions, hbOver,
                            hbJudged, dropped);
                }
            }
        }
    }

    public static void main(String[] args) {
        String ray = System.getProperty("trigger.ray");
        if (ray != null) {
            rayRuns(ray);
            return;
        }
        int failures = verify(true);
        System.out.println(failures == 0 ? "\nTRIGGERBOT: ALL OK" : "\nTRIGGERBOT: " + failures + " ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }
}
