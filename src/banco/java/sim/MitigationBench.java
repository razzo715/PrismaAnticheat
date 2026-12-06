package sim;

import dev.prisma.ac.data.PlayerData;
import dev.prisma.ac.mitigation.Mitigation;
import dev.prisma.ac.util.Clock;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * 0.12.1: the corrections after a flag (Mitigation), inside bancoUnita.
 *
 * With the real scenarios of the movement bench (Scenarios): every honest player must stay free of corrections,
 * fly and nofall must be corrected (brought back to the ground, fall damage). For the other types (blocks, hits,
 * inventory) the rules are tested directly.
 */
public final class MitigationBench {

    private MitigationBench() {
    }

    public static void run(BiConsumer<String, Boolean> expect) {
        Mitigation.Config saved = Mitigation.config();
        try {
            kinds(expect);
            shipped(expect);
            Mitigation.load(new dev.prisma.ac.compat.BukkitConfigView(new YamlConfiguration())); // code defaults
            rules(expect);
            scenarios(expect);
            teleports(expect);
        } finally {
            Mitigation.testHook = null;
            YamlConfiguration restore = new YamlConfiguration();
            restore.set("mitigation.enabled", saved.enabled);
            Mitigation.load(new dev.prisma.ac.compat.BukkitConfigView(restore));
        }
    }

    private static void kinds(BiConsumer<String, Boolean> expect) {
        expect.accept("corrections: fly, speed, timer, simulation -> set back",
                Mitigation.kindOf("Movement", "fly") == Mitigation.Kind.SETBACK
                        && Mitigation.kindOf("Movement", "speed") == Mitigation.Kind.SETBACK
                        && Mitigation.kindOf("Movement", "timer") == Mitigation.Kind.SETBACK
                        && Mitigation.kindOf("Movement", "simulation") == Mitigation.Kind.SETBACK
                        && Mitigation.kindOf("BadPackets", "badpackets") == Mitigation.Kind.SETBACK
                        && Mitigation.kindOf("Packet", "blink") == Mitigation.Kind.SETBACK);
        expect.accept("corrections: scaffold, godbridge, baritone, nuker -> blocks cancelled",
                Mitigation.kindOf("Scaffold", "scaffold") == Mitigation.Kind.BLOCKS
                        && Mitigation.kindOf("Scaffold", "godbridge") == Mitigation.Kind.BLOCKS
                        && Mitigation.kindOf("World", "baritone") == Mitigation.Kind.BLOCKS
                        && Mitigation.kindOf("World", "nuker") == Mitigation.Kind.BLOCKS);
        expect.accept("corrections: vehicles -> dismount, nofall -> damage, aim/combat -> hits, inventory -> click",
                Mitigation.kindOf("Movement", "boatfly") == Mitigation.Kind.DISMOUNT
                        && Mitigation.kindOf("Movement", "boatphysics") == Mitigation.Kind.NONE
                        && Mitigation.kindOf("Movement", "horsephysics") == Mitigation.Kind.NONE
                        && Mitigation.kindOf("Movement", "pigphysics") == Mitigation.Kind.NONE
                        && Mitigation.kindOf("Movement", "striderphysics") == Mitigation.Kind.NONE
                        && Mitigation.kindOf("Movement", "riptidephysics") == Mitigation.Kind.NONE
                        && Mitigation.kindOf("Movement", "nofall") == Mitigation.Kind.FALL
                        && Mitigation.kindOf("Combat", "killaura") == Mitigation.Kind.HITS
                        && Mitigation.kindOf("Aim", "snap") == Mitigation.Kind.HITS
                        && Mitigation.kindOf("Inventory", "inventory") == Mitigation.Kind.INVENTORY
                        && Mitigation.kindOf("Packet", "autorespawn") == Mitigation.Kind.NONE);
        expect.accept("corrections: autototem -> click and hand swap, fastuse -> item use",
                Mitigation.kindOf("Combat", "autototem") == Mitigation.Kind.INVENTORY
                        && Mitigation.kindOf("Packet", "fastuse") == Mitigation.Kind.USE
                        && Mitigation.kindOf("Packet", "pingspoof") == Mitigation.Kind.HITS);
    }

    private static void shipped(BiConsumer<String, Boolean> expect) {
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        Mitigation.Config c = Mitigation.Config.from(new dev.prisma.ac.compat.BukkitConfigView(cfg).section("mitigation"));
        expect.accept("corrections: mitigation section of the config (on, setback, 1000/2000 ms)",
                c.enabled && c.setback && c.hitCancelMs == 1000L && c.placeCancelMs == 2000L
                        && c.breakCancelMs == 2000L && c.maxDistance == 30.0);
        expect.accept("corrections: simulation sets back, physics does not (until it is validated)",
                cfg.getInt("checks.simulation.setback") == 1 && cfg.getInt("checks.physics.setback") == 0);
    }

    /** The rules on a fake player, without a server. */
    private static void rules(BiConsumer<String, Boolean> expect) {
        List<String> actions = new ArrayList<>();
        Mitigation.testHook = (d, a) -> actions.add(a);
        Clock.set(5_000_000L);
        PlayerData data = new PlayerData(new UUID(9, 9), "prova");
        Map<String, Double> own = new HashMap<>();
        Mitigation.Setting s = (k, f) -> own.getOrDefault(k, f);

        Mitigation.apply("Scaffold", "scaffold", data, s);
        long now = Clock.millis();
        expect.accept("corrections: after a scaffold flag, placing and breaking are cancelled for 2 s",
                data.getMitigation().isPlacingBlocked(now + 1999) && !data.getMitigation().isPlacingBlocked(now + 2001)
                        && data.getMitigation().isBreakingBlocked(now + 1000));
        PlayerData db = new PlayerData(new UUID(9, 16), "provaB");
        Mitigation.apply("World", "baritone", db, s);
        expect.accept("corrections: baritone by default cancels breaking, not placing (crystal PvP)",
                db.getMitigation().isBreakingBlocked(now + 1000) && !db.getMitigation().isPlacingBlocked(now + 1));
        own.put("placeCancelMs", 500.0);
        PlayerData d2 = new PlayerData(new UUID(9, 10), "prova2");
        Mitigation.apply("World", "baritone", d2, s);
        expect.accept("corrections: the check's placeCancelMs overrides the general one (baritone 500 ms)",
                d2.getMitigation().isPlacingBlocked(now + 400) && !d2.getMitigation().isPlacingBlocked(now + 600));
        own.clear();

        PlayerData du = new PlayerData(new UUID(9, 17), "provaU");
        Mitigation.apply("Packet", "fastuse", du, s);
        expect.accept("corrections: fast XP -> item use and placing cancelled for 2 s",
                du.getMitigation().isUseBlocked(now + 1999) && !du.getMitigation().isUseBlocked(now + 2001)
                        && du.getMitigation().isPlacingBlocked(now + 1000) && !du.areAttacksBlocked());
        PlayerData d3 = new PlayerData(new UUID(9, 11), "prova3");
        Mitigation.apply("Combat", "killaura", d3, s);
        expect.accept("corrections: killaura -> hits cancelled 1 s (general)",
                d3.areAttacksBlocked() && d3.getAttackBlockRemaining() <= 1000L && d3.getAttackBlockRemaining() > 900L);

        actions.clear();
        PlayerData d4 = new PlayerData(new UUID(9, 12), "prova4");
        d4.getMitigation().resetTo(1.0, 64.0, 1.0, now);
        Mitigation.apply("Movement", "fly", d4, s);
        Mitigation.apply("Movement", "fly", d4, s); // within 250 ms: only one
        expect.accept("corrections: fly -> setback to the safe position, one every 250 ms " + actions,
                actions.size() == 1 && actions.get(0).equals("setback 64.0"));

        actions.clear();
        own.put("mitigate", 0.0);
        PlayerData d5 = new PlayerData(new UUID(9, 13), "prova5");
        d5.getMitigation().resetTo(1.0, 64.0, 1.0, now);
        Mitigation.apply("Movement", "fly", d5, s);
        Mitigation.apply("Scaffold", "scaffold", d5, s);
        expect.accept("corrections: mitigate 0 -> nothing", actions.isEmpty() && !d5.getMitigation().isPlacingBlocked(now));
        own.clear();
        own.put("setback", 0.0);
        PlayerData d6 = new PlayerData(new UUID(9, 14), "prova6");
        d6.getMitigation().resetTo(1.0, 64.0, 1.0, now);
        Mitigation.apply("Movement", "physics", d6, s);
        expect.accept("corrections: check setback 0 (physics) -> no setback", actions.isEmpty());
        own.clear();

        YamlConfiguration off = new YamlConfiguration();
        off.set("mitigation.enabled", false);
        Mitigation.load(new dev.prisma.ac.compat.BukkitConfigView(off));
        PlayerData d7 = new PlayerData(new UUID(9, 15), "prova7");
        d7.getMitigation().resetTo(1.0, 64.0, 1.0, now);
        Mitigation.apply("Movement", "fly", d7, s);
        Mitigation.apply("Combat", "reach", d7, s);
        expect.accept("corrections: mitigation.enabled false -> nothing", actions.isEmpty() && !d7.areAttacksBlocked());
        Mitigation.load(new dev.prisma.ac.compat.BukkitConfigView(new YamlConfiguration()));
    }

    /** The movement bench scenarios, with the corrections counted. */
    private static void scenarios(BiConsumer<String, Boolean> expect) {
        Map<String, List<String>> got = new HashMap<>();
        int honest = 0;
        int honestCorrected = 0;
        List<String> wrong = new ArrayList<>();
        for (Scenarios.Case c : Scenarios.cases()) {
            List<String> actions = new ArrayList<>();
            Mitigation.testHook = (d, a) -> actions.add(a);
            Bench.Result result = null;
            try {
                result = c.maker.run(Scenarios.PERFECT, true, 1L);
            } catch (RuntimeException broken) {
                actions.add("error " + broken);
            }
            Mitigation.testHook = null;
            // 0.12.1: the rotations of these scenarios are synthetic (smooth curves, not mouse steps) and the aim
            // checks have their own bench (Bench ignores their flags): the hit cancels they cause do not count.
            // Before, the old cinematic detector took those curves for the cinematic camera and hid them.
            if (result != null && result.flags.isEmpty() && !result.aim.isEmpty()) {
                actions.removeIf(a -> a.startsWith("colpi "));
            }
            got.put(c.name, actions);
            if (!c.cheat) {
                honest++;
                if (!actions.isEmpty()) {
                    honestCorrected++;
                    if (wrong.size() < 3) {
                        wrong.add(c.name + " " + actions.subList(0, Math.min(3, actions.size())));
                    }
                }
            }
        }
        expect.accept("corrections: " + honest + " honest players of the bench, none corrected " + wrong, honestCorrected == 0);
        List<String> fly = got.getOrDefault("FLY hover", List.of());
        boolean backToGround = !fly.isEmpty();
        for (String a : fly) {
            if (a.startsWith("setback ")) {
                backToGround &= Math.abs(Double.parseDouble(a.substring(8)) - 64.0) < 0.01;
            }
        }
        expect.accept("corrections: FLY hover brought back to the ground (y 64) " + fly.size() + " times",
                backToGround && fly.stream().anyMatch(a -> a.startsWith("setback ")));
        List<String> nofall = got.getOrDefault("NOFALL (dichiara terra in caduta)", List.of());
        boolean damage = nofall.stream().anyMatch(a -> a.startsWith("caduta ") && Double.parseDouble(a.substring(7)) > 20.0);
        boolean onTop = nofall.stream().filter(a -> a.startsWith("setback ")).allMatch(a ->
                Double.parseDouble(a.substring(8)) >= 93.999);
        expect.accept("corrections: NOFALL from 30 blocks -> the server applies the fall, setback only on the platform "
                + nofall, damage && onTop);
    }

    /**
     * 0.12.1: client teleports (Mitigation.impossibleMove). The server applies a splash to whoever is within
     * range in the tick it lands, and a hit from the accepted position: a one-tick "jump and return" is enough.
     * Out and back are two wrong packets: the simulation buffer (flag above 2) reaches 2 and stops.
     * The correction must start at the outbound packet: hits cancelled and setback.
     */
    private static void teleports(BiConsumer<String, Boolean> expect) {
        // 1) one packet 3 blocks sideways and the next one back, only once (splash dodge)
        for (boolean te : new boolean[]{true, false}) {
            for (Bench.Net net : new Bench.Net[]{Scenarios.PERFECT, Scenarios.TERRIBLE}) {
                double[] out = new double[2];
                List<String> acts = new ArrayList<>();
                Bench.Result r = withHook(acts, () -> Bench.run(Scenarios.flat(), 0.5, 64, 0.5, 200,
                        Scenarios.constant(1, 0, false, true), null, new Bench.Cheat() {
                            public void apply(Client c, Client.Input in, int i) {
                                if (i == 100) {
                                    c.x += 3.0;
                                    out[0] = c.x;
                                    out[1] = c.z;
                                } else if (i == 101) {
                                    c.x -= 3.0;
                                }
                            }
                        }, net, te, 1L, null, null));
                expect.accept("corrections: dodge (3 blocks sideways and back, " + (te ? "1.21.2+" : "legacy") + ", "
                        + net.name + ") -> hits cancelled and setback at the outbound packet " + acts
                        + " flag=" + r.flags, firstAt(acts, "istantaneo simulation", out, true)
                        && firstAt(acts, "setback", out, false));
            }
        }

        // 2) the hit from afar: 2 blocks forward, hit, back. The hit arrives AFTER the movement: it must be cancelled
        double[] fwd = new double[2];
        List<String> hit = new ArrayList<>();
        withHook(hit, () -> Bench.run(Scenarios.flat(), 0.5, 64, 0.5, 200, Scenarios.constant(1, 0, false, true), null,
                new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (i == 100) {
                            c.z += 2.0;
                            fwd[0] = c.x;
                            fwd[1] = c.z;
                        } else if (i == 101) {
                            c.z -= 2.0;
                        }
                    }
                }, Scenarios.JITTER, true, 1L, null, null));
        expect.accept("corrections: hit with a teleport (2 blocks forward and back) -> hit cancelled at once " + hit,
                firstAt(hit, "istantaneo simulation", fwd, true));

        // 3) the same split into 3 positions of 0.4 in the same tick (1.21.2+): no step, on its own, is
        // impossible (simulation does not reach 0.5), and 2 extra positions are not enough for the timer B flag (which
        // only comes on the return, one tick after the dodge). Before: no correction in the tick of the dodge
        double[] spl = new double[2];
        List<String> sp = new ArrayList<>();
        Bench.Result rs = withHook(sp, () -> Bench.run(Scenarios.flat(), 0.5, 64, 0.5, 200,
                Scenarios.constant(1, 0, false, true), null, new Bench.Cheat() {
                    public void apply(Client c, Client.Input in, int i) {
                        if (i == 100) {
                            c.x += 1.2;
                            spl[0] = c.x;
                            spl[1] = c.z;
                        } else if (i == 101) {
                            c.x -= 1.2;
                        }
                    }

                    public double[][] before(Client c, int i, double[] sent) {
                        if (i != 100 && i != 101) {
                            return null;
                        }
                        double[][] steps = new double[2][];
                        for (int k = 1; k <= 2; k++) {
                            double f = k / 3.0;
                            steps[k - 1] = new double[]{sent[0] + (c.x - sent[0]) * f, sent[1] + (c.y - sent[1]) * f,
                                    sent[2] + (c.z - sent[2]) * f};
                        }
                        return steps;
                    }
                }, Scenarios.PERFECT, true, 1L, null, null));
        boolean timer = sp.stream().anyMatch(a -> a.startsWith("istantaneo timer"));
        boolean back = sp.stream().anyMatch(a -> a.startsWith("setback"));
        expect.accept("corrections: split teleport (1.2 blocks in 3 positions in the same tick) -> timer, "
                + "hits cancelled and setback in the tick of the dodge " + sp + " flag=" + rs.flags, timer && back
                && firstAt(sp, "istantaneo timer", spl, true) && firstAt(sp, "setback", spl, false)
                && sp.stream().filter(a -> a.startsWith("istantaneo timer")).allMatch(a -> a.contains("colpi-annullati")));

        // 4) the honest ones: no instant correction, with all networks, with and without tick end
        int runs = 0;
        List<String> wrong = new ArrayList<>();
        Bench.Net[] nets = {Scenarios.PERFECT, Scenarios.JITTER, Scenarios.STALLS, Scenarios.TERRIBLE};
        for (Scenarios.Case c : Scenarios.cases()) {
            if (c.cheat) {
                continue;
            }
            for (boolean te : new boolean[]{true, false}) {
                for (Bench.Net net : nets) {
                    for (long seed = 1; seed <= 2; seed++) {
                        List<String> acts = new ArrayList<>();
                        long s = seed;
                        try {
                            withHook(acts, () -> c.maker.run(net, te, s));
                        } catch (RuntimeException broken) {
                            acts.add("istantaneo error " + broken);
                        }
                        runs++;
                        acts.removeIf(a -> !a.startsWith("istantaneo"));
                        if (!acts.isEmpty() && wrong.size() < 4) {
                            wrong.add(c.name + " [" + (te ? "1.21.2+" : "legacy") + ", " + net.name + "] " + acts.get(0));
                        }
                    }
                }
            }
        }
        expect.accept("corrections: honest players in " + runs + " runs (4 networks, with and without tick end) without impossible "
                + "moves " + wrong, wrong.isEmpty());
    }

    /** Runs with the corrections recorded in {@code acts}; for "istantaneo" (instant) also whether hits were cancelled. */
    private static Bench.Result withHook(List<String> acts, java.util.function.Supplier<Bench.Result> run) {
        Mitigation.testHook = (d, a) -> {
            double[] pos = d.getPacketPosition();
            String where = pos == null ? "" : String.format(java.util.Locale.ROOT, " @%.2f,%.2f", pos[0], pos[2]);
            acts.add(a + (a.startsWith("istantaneo") ? (d.areAttacksBlocked() ? " colpi-annullati" : " colpi-liberi")
                    : "") + where);
        };
        try {
            return run.get();
        } finally {
            Mitigation.testHook = null;
        }
    }

    /** The first {@code prefix} correction started at the packet at {x, z} (and with hits cancelled). */
    private static boolean firstAt(List<String> acts, String prefix, double[] xz, boolean hitsCancelled) {
        for (String a : acts) {
            if (a.startsWith(prefix)) {
                int at = a.lastIndexOf(" @");
                String[] p = at < 0 ? new String[0] : a.substring(at + 2).split(",");
                boolean here = p.length == 2 && Math.abs(Double.parseDouble(p[0]) - xz[0]) < 0.01
                        && Math.abs(Double.parseDouble(p[1]) - xz[1]) < 0.01;
                return here && (!hitsCancelled || a.contains("colpi-annullati"));
            }
        }
        return false;
    }
}
