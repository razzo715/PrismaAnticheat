package sim;

import dev.prisma.ac.client.ChannelSession;
import dev.prisma.ac.client.ClientChannelService;
import dev.prisma.ac.client.Payloads;
import dev.prisma.ac.client.SpoofRules;
import dev.prisma.ac.modcheck.SignProbe;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.BiConsumer;

/**
 * 0.12.1: client brands and channels, and the nine-key modcheck per sign (inside bancoUnita).
 *
 * <h3>The sequences</h3>
 * Each file in {@code src/banco/canali} is one join: the log lines ({@code channels.log}, or
 * {@code /prisma canali <player>}) and a header with what is not in the packets and the expected verdict:
 * <pre>
 *   # client: Fabric + Fabric API
 *   # atteso: nessuno                   (or: vanillaWithChannels, modcheckMismatch)
 *   # modcheck: trovato Meteor Client   (protezione OpSec | bloccato | riciclato | niente)
 *   # uuid: bedrock                     (default: java)
 *   # floodgate: si                     (no | assente)
 *   # severo: si                        (turns on the weak rules)
 *   config minecraft:brand fabric
 *   config c:register fabric:registry/sync
 *   decidi                              (from here on: after the join)
 *   play minecraft:register tardi:canale
 * </pre>
 * The lines go through the real bytes (brand with its length, zero-separated channels, c:register in the
 * common-networking format), so packet reading is tested too. The rules are those of the shipped config.yml.
 * The "reconstructed" sequences must be replaced with the real ones as soon as they are available.
 */
public final class BrandBench {

    private BrandBench() {
    }

    public static void run(BiConsumer<String, Boolean> expect) {
        payloads(expect);
        signProbe(expect);
        YamlConfiguration config = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
        shippedConfig(config, expect);
        sequences(config, expect);
    }

    // ------------------------------------------------------------------ packets

    private static void payloads(BiConsumer<String, Boolean> expect) {
        expect.accept("channels: brand with the VarInt length", "fabric".equals(Payloads.readString(mcString("fabric"))));
        expect.accept("channels: brand without the length (odd clients)",
                "vanilla".equals(Payloads.readString("vanilla".getBytes(StandardCharsets.UTF_8))));
        expect.accept("channels: minecraft:register separated by zero",
                Payloads.splitChannels(zeroJoined("a:x", "b:y", "c:z")).equals(Arrays.asList("a:x", "b:y", "c:z")));
        List<String> common = Payloads.commonRegister(commonRegister("play", "fabric:a", "c:version"));
        expect.accept("channels: c:register (version, phase, list) " + common,
                common != null && common.equals(Arrays.asList("fabric:a", "c:version")));
        expect.accept("channels: broken c:register -> null (read as register)",
                Payloads.commonRegister(zeroJoined("x:y")) == null);
        expect.accept("channels: no colors or line breaks in names",
                Payloads.clean("§cfab&ric\n:x y").equals("cfabric:xy"));
        expect.accept("channels: kind() recognizes the old ViaVersion channels",
                Payloads.kind("MC|Brand") == Payloads.Kind.BRAND && Payloads.kind("REGISTER") == Payloads.Kind.REGISTER);
    }

    // ------------------------------------------------------------------ nine-key modcheck

    private static void signProbe(BiConsumer<String, Boolean> expect) {
        List<SignProbe.Key> keys = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            String line = i == 5 ? "Meteor Client=key.meteor-client.open-gui"
                    : i == 6 ? "Freecam=keybind:key.freecam.toggle"
                    : i == 9 ? "OpSec (protezione)=avviso:opsec.config.title"
                    : "Mod" + i + "=key.mod" + i + ".x";
            keys.add(SignProbe.Key.parse(line));
        }
        expect.accept("modcheck 0.12.1: 'avviso:' read as protection", keys.get(8).notice
                && keys.get(8).key.equals("opsec.config.title") && !keys.get(4).notice);
        SignProbe probe = new SignProbe(keys, "prisma-nove", "~nOnce");
        String[] json = probe.jsonLines();
        String sep = SignProbe.SEPARATOR;
        expect.accept("modcheck 0.12.1: three keys per line, separated " + json[1].substring(0, 40),
                json[0].startsWith("{\"translate\":\"%s" + sep + "%s" + sep + "%s\",\"with\":[")
                        && json[1].contains("{\"keybind\":\"key.freecam.toggle\"}")
                        && json[3].startsWith("{\"translate\":\"key.jump\""));
        String fb = "prisma-nove";
        String n = "~nOnce";
        String vanilla2 = fb + sep + fb + sep + fb;
        SignProbe.Result clean = probe.evaluate(new String[]{vanilla2 + n,
                fb + sep + fb + sep + "key.freecam.toggle" + n, fb + sep + fb + sep + fb + n, "Jump" + n});
        expect.accept("modcheck 0.12.1: vanilla client (fallbacks and raw key) -> clean",
                clean.detected.isEmpty() && clean.notices.isEmpty() && !clean.blocked && !clean.incoherent);
        SignProbe.Result meteor = probe.evaluate(new String[]{vanilla2 + n,
                fb + sep + "Open GUI" + sep + "F8" + n, fb + sep + fb + sep + fb + n, "Jump" + n});
        expect.accept("modcheck 0.12.1: Meteor and Freecam in the middle of the line " + meteor.detected,
                meteor.detected.size() == 2 && meteor.detected.get(0).startsWith("Meteor Client")
                        && meteor.detected.get(1).startsWith("Freecam (tasto"));
        SignProbe.Result opsec = probe.evaluate(new String[]{vanilla2 + n,
                fb + sep + fb + sep + "key.freecam.toggle" + n, fb + sep + fb + sep + "OpSec settings" + n, "Jump" + n});
        expect.accept("modcheck 0.12.1: OpSec -> protection, not a cheat client " + opsec.notices,
                opsec.detected.isEmpty() && opsec.notices.size() == 1 && opsec.notices.get(0).startsWith("OpSec"));
        SignProbe.Result cut = probe.evaluate(new String[]{fb + sep + fb + n,
                fb + sep + fb + sep + "key.freecam.toggle" + n, vanilla2 + n, "Jump" + n});
        expect.accept("modcheck 0.12.1: missing pieces in a line -> blocked, no evidence",
                cut.blocked && cut.detected.isEmpty());
        // with three keys or fewer the sign is identical to before (one per line, "%s")
        List<SignProbe.Key> three = new ArrayList<>(keys.subList(0, 3));
        expect.accept("modcheck 0.12.1: three keys -> one per line as before",
                new SignProbe(three, "prisma-x").jsonLines()[2].startsWith("{\"translate\":\"%s\",\"with\":[{\"translate\":\"key.mod3.x\""));
    }

    private static void shippedConfig(YamlConfiguration config, BiConsumer<String, Boolean> expect) {
        List<String> raw = config.getStringList("checks.modcheck.keys");
        int parsed = 0;
        for (String line : raw) {
            if (SignProbe.Key.parse(line) != null) {
                parsed++;
            }
        }
        expect.accept("modcheck: the " + raw.size() + " config keys are all readable (" + parsed + ")",
                raw.size() >= 50 && parsed == raw.size());
        // 0.12.1: automatic modcheck action (kick/ban), off by default, with the safeguard
        expect.accept("modcheck: automatic action off by default, safeguard at 3 players/hour, reason client",
                config.getInt("checks.modcheck.action", -1) == 0 && config.getInt("checks.modcheck.actionMaxPerHour") == 3
                        && "client".equals(config.getString("checks.modcheck.punishReason")));
        YamlConfiguration reasons = YamlConfiguration.loadConfiguration(new File("src/main/resources/punishments.yml"));
        expect.accept("modcheck: reason 'client' in the punishments (ban 30d, then permanent)",
                "BAN".equals(reasons.getString("reasons.client.type")) && "30d, perm".equals(reasons.getString("reasons.client.durations")));
        dev.prisma.ac.modcheck.ModCheckService.ActionGuard guard = new dev.prisma.ac.modcheck.ModCheckService.ActionGuard();
        long t0 = 1_000_000L;
        boolean three = guard.allows("Meteor Client", new java.util.UUID(1, 1), t0, 3)
                && guard.allows("Meteor Client", new java.util.UUID(1, 2), t0 + 1000, 3)
                && guard.allows("Meteor Client", new java.util.UUID(1, 3), t0 + 2000, 3)
                && guard.allows("Meteor Client", new java.util.UUID(1, 1), t0 + 3000, 3); // same as before
        boolean fourth = guard.allows("Meteor Client", new java.util.UUID(1, 4), t0 + 4000, 3);
        boolean other = guard.allows("Freecam", new java.util.UUID(1, 4), t0 + 4000, 3);
        boolean later = guard.allows("Meteor Client", new java.util.UUID(1, 5), t0 + 3_700_000L, 3);
        expect.accept("modcheck: the safeguard stops the action at the 4th different player with the same mod within an hour",
                three && !fourth && other && later);
        SpoofRules rules = SpoofRules.from(config.getConfigurationSection("client-brand"));
        expect.accept("channels: config expressions valid " + rules.getErrors(), rules.getErrors().isEmpty());
        expect.accept("channels: 'osserva' by default (data first, then the rules)",
                "osserva".equals(config.getString("client-brand.mode")));
    }

    // ------------------------------------------------------------------ sequences

    private static void sequences(YamlConfiguration config, BiConsumer<String, Boolean> expect) {
        File dir = new File("src/banco/canali");
        File[] files = dir.listFiles((d, name) -> name.endsWith(".txt"));
        if (files == null || files.length == 0) {
            expect.accept("channels: sequences in src/banco/canali", false);
            return;
        }
        Arrays.sort(files);
        for (File file : files) {
            try {
                replay(file, config, expect);
            } catch (IOException | RuntimeException broken) {
                expect.accept("channels: " + file.getName() + " unreadable (" + broken + ")", false);
            }
        }
    }

    private static void replay(File file, YamlConfiguration config, BiConsumer<String, Boolean> expect) throws IOException {
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        String client = file.getName();
        TreeSet<String> wanted = new TreeSet<>();
        SpoofRules.ModcheckView modcheck = null;
        SpoofRules.Context ctx = new SpoofRules.Context();
        boolean strict = false;
        ChannelSession s = new ChannelSession(0L);
        long now = 1L;
        boolean decided = false;
        TreeSet<String> fired = new TreeSet<>();
        SpoofRules rules = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#")) {
                String h = line.substring(1).trim();
                String low = h.toLowerCase(Locale.ROOT);
                String value = h.contains(":") ? h.substring(h.indexOf(':') + 1).trim() : "";
                if (low.startsWith("client:")) {
                    client = value;
                } else if (low.startsWith("atteso:")) {
                    String list = value.contains("(") ? value.substring(0, value.indexOf('(')) : value;
                    for (String r : list.split(",")) {
                        String id = r.trim();
                        if (!id.isEmpty() && !id.equalsIgnoreCase("nessuno")) {
                            wanted.add(id);
                        }
                    }
                } else if (low.startsWith("modcheck:")) {
                    String v = value.toLowerCase(Locale.ROOT);
                    modcheck = v.startsWith("trovato") ? new SpoofRules.ModcheckView(value.substring(7).trim(), null, false, false)
                            : v.startsWith("protezione") ? new SpoofRules.ModcheckView(null, value.substring(10).trim(), false, false)
                            : v.startsWith("bloccato") ? new SpoofRules.ModcheckView(null, null, true, false)
                            : v.startsWith("riciclato") ? new SpoofRules.ModcheckView(null, null, false, true)
                            : new SpoofRules.ModcheckView(null, null, false, false);
                } else if (low.startsWith("uuid:")) {
                    ctx.bedrockUuid = value.toLowerCase(Locale.ROOT).startsWith("bedrock");
                } else if (low.startsWith("floodgate:")) {
                    String v = value.toLowerCase(Locale.ROOT);
                    ctx.floodgate = v.startsWith("si") ? Boolean.TRUE : v.startsWith("no") ? Boolean.FALSE : null;
                } else if (low.startsWith("severo:")) {
                    strict = value.toLowerCase(Locale.ROOT).startsWith("si");
                }
                continue;
            }
            if (rules == null) {
                YamlConfiguration copy = YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
                ConfigurationSection section = copy.getConfigurationSection("client-brand");
                section.set("strict", strict);
                rules = SpoofRules.from(section);
            }
            if (line.equals("decidi")) {
                decided = true;
                decide(s, rules, ctx, modcheck, fired);
                continue;
            }
            feed(s, line, now++);
        }
        if (rules == null) {
            rules = SpoofRules.from(config.getConfigurationSection("client-brand"));
        }
        if (!decided) {
            decide(s, rules, ctx, modcheck, fired);
        }
        SpoofRules.Finding change = rules.evaluateChanges(s, ctx);
        if (change != null) {
            fired.add(change.rule);
        }
        expect.accept("channels: " + client + " -> " + (fired.isEmpty() ? "no rule" : fired)
                + (wanted.equals(fired) ? "" : " (expected " + (wanted.isEmpty() ? "none" : wanted) + ")"),
                wanted.equals(fired));
    }

    private static void decide(ChannelSession s, SpoofRules rules, SpoofRules.Context ctx,
                               SpoofRules.ModcheckView modcheck, TreeSet<String> fired) {
        s.decide();
        for (SpoofRules.Finding f : rules.evaluate(s, ctx)) {
            fired.add(f.rule);
        }
        SpoofRules.Finding m = rules.evaluateModcheck(s, modcheck, ctx);
        if (m != null) {
            fired.add(m.rule);
        }
    }

    /** A log line, rebuilt as bytes and passed through the real reader. */
    private static void feed(ChannelSession s, String line, long now) {
        String[] parts = line.split(" ", 3);
        String phase = parts[0];
        if (parts.length >= 2 && parts[1].equals("fine")) {
            s.configEnd(now);
            return;
        }
        String channel = parts.length > 1 ? parts[1] : "";
        String rest = parts.length > 2 ? parts[2] : "";
        byte[] data;
        switch (Payloads.kind(channel)) {
            case BRAND -> data = rest.equals("\"\"") ? mcString("") : mcString(rest);
            case REGISTER, UNREGISTER -> data = zeroJoined(rest.isEmpty() ? new String[0] : rest.split(" "));
            case COMMON_REGISTER -> data = commonRegister("play", rest.isEmpty() ? new String[0] : rest.split(" "));
            default -> {
                int bytes = 0;
                if (rest.startsWith("(") && rest.contains(" byte")) {
                    bytes = Integer.parseInt(rest.substring(1, rest.indexOf(' ')).trim());
                }
                data = new byte[bytes];
            }
        }
        ClientChannelService.record(s, phase, channel, data, now);
    }

    // ------------------------------------------------------------------ bytes

    private static byte[] mcString(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, s);
        return out.toByteArray();
    }

    private static byte[] zeroJoined(String... names) {
        return String.join("\0", names).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] commonRegister(String phase, String... channels) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarInt(out, 1);
        writeString(out, phase);
        writeVarInt(out, channels.length);
        for (String c : channels) {
            writeString(out, c);
        }
        return out.toByteArray();
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }
}
