package dev.prisma.ac.client;

import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 0.12.1: the rules on brand and channels, from the strongest to the weakest. Pure logic: the same log lines,
 * in the bench, give the same verdicts.
 *
 * <table>
 *   <tr><th>rule</th><th>strength</th><th>what it means</th></tr>
 *   <tr><td>vanillaWithChannels</td><td>strong</td><td>"vanilla" brand with channels: a vanilla client does not
 *       register any (AntiSpoof's default rule)</td></tr>
 *   <tr><td>modcheckMismatch</td><td>strong</td><td>the modcheck sees a mod (or a protection), brand and channels
 *       say vanilla: something is hiding it</td></tr>
 *   <tr><td>knownCheat</td><td>strong</td><td>brand or channels of a known cheat client</td></tr>
 *   <tr><td>fakeBedrock</td><td>strong</td><td>Bedrock UUID that Floodgate does not know: it pretends to be
 *       Bedrock (many checks exclude Bedrock players)</td></tr>
 *   <tr><td>noBrand</td><td>medium</td><td>no brand: bots, odd clients, some proxies</td></tr>
 *   <tr><td>notAllowed</td><td>medium</td><td>brand outside allowedBrands (if the list is not empty)</td></tr>
 *   <tr><td>loaderWithoutChannels</td><td>weak</td><td>brand of a mod loader without its channels (Fabric without
 *       Fabric API registers none): only in strict mode</td></tr>
 *   <tr><td>changedMidGame</td><td>weak</td><td>brand or channels that change after the decision (some mods
 *       register late): only in strict mode</td></tr>
 * </table>
 * Bedrock (Geyser/Floodgate) is excluded from everything except fakeBedrock. Spoofing the brand is not cheating
 * (OpSec does it for privacy): only warnings come out of here, never punishments.
 */
public final class SpoofRules {

    public enum Strength {
        FORTE, MEDIA, DEBOLE
    }

    /** A verdict. */
    public static final class Finding {
        public final String rule;
        public final Strength strength;
        public final String text;

        public Finding(String rule, Strength strength, String text) {
            this.rule = rule;
            this.strength = strength;
            this.text = text;
        }

        @Override
        public String toString() {
            return rule + " (" + strength.name().toLowerCase(Locale.ROOT) + "): " + text;
        }
    }

    /** What the modcheck said (null = not finished yet, or disabled). */
    public static final class ModcheckView {
        /** clients found ("Meteor Client"), null if none */
        public final String found;
        /** protections found (keys "avviso:", e.g. OpSec), null if none */
        public final String protection;
        /** blocked translations */
        public final boolean blocked;
        /** recycled answer (AutoSign) */
        public final boolean recycled;

        public ModcheckView(String found, String protection, boolean blocked, boolean recycled) {
            this.found = found;
            this.protection = protection;
            this.blocked = blocked;
            this.recycled = recycled;
        }

        public boolean anything() {
            return found != null || protection != null || blocked || recycled;
        }

        public String describe() {
            List<String> parts = new ArrayList<>(3);
            if (found != null) {
                parts.add(found);
            }
            if (protection != null) {
                parts.add(dev.prisma.ac.gui.Lang.t("protezione ", "protection ") + protection);
            }
            if (blocked) {
                parts.add(dev.prisma.ac.gui.Lang.t("traduzioni bloccate", "translations blocked"));
            }
            if (recycled) {
                parts.add(dev.prisma.ac.gui.Lang.t("risposta riciclata", "recycled response"));
            }
            return String.join(", ", parts);
        }
    }

    /** What is not in the packets. */
    public static final class Context {
        /** UUID with the first 64 bits at zero: Floodgate (Bedrock), or someone imitating it */
        public boolean bedrockUuid;
        /** Floodgate: true/false if present on the server, null if absent (it cannot be verified) */
        public Boolean floodgate;
    }

    public static final String[] RULES = {"vanillaWithChannels", "modcheckMismatch", "knownCheat", "fakeBedrock",
            "noBrand", "notAllowed", "loaderWithoutChannels", "changedMidGame"};

    private boolean strict;
    private final java.util.Set<String> off = new java.util.HashSet<>();
    private List<Pattern> vanilla = list("^vanilla$");
    private List<Pattern> allowed = Collections.emptyList();
    private List<Pattern> deniedBrands = Collections.emptyList();
    private List<Pattern> deniedChannels = Collections.emptyList();
    private List<Pattern> ignored = list("^bungeecord:main$", "^bungeecord$");
    private List<Pattern[]> loaders = new ArrayList<>();
    /** The badly written expressions in the config (for the console). */
    private final List<String> errors = new ArrayList<>();

    public SpoofRules() {
        loaders.add(new Pattern[]{compile("^fabric"), compile("^(fabric|c):")});
    }

    /** The client-brand section of the config. */
    public static SpoofRules from(ConfigurationSection section) {
        SpoofRules r = new SpoofRules();
        if (section == null) {
            return r;
        }
        r.strict = section.getBoolean("strict", false);
        ConfigurationSection rules = section.getConfigurationSection("rules");
        for (String rule : RULES) {
            if (rules != null && !rules.getBoolean(rule, true)) {
                r.off.add(rule);
            }
        }
        if (section.isList("vanillaBrands")) {
            r.vanilla = r.patterns(section.getStringList("vanillaBrands"));
        }
        r.allowed = r.patterns(section.getStringList("allowedBrands"));
        r.deniedBrands = r.patterns(section.getStringList("deniedBrands"));
        r.deniedChannels = r.patterns(section.getStringList("deniedChannels"));
        if (section.isList("ignoredChannels")) {
            r.ignored = r.patterns(section.getStringList("ignoredChannels"));
        }
        if (section.isList("loaderChannels")) {
            r.loaders = new ArrayList<>();
            for (String line : section.getStringList("loaderChannels")) {
                int arrow = line.indexOf("->");
                if (arrow <= 0) {
                    r.errors.add(line + dev.prisma.ac.gui.Lang.t(" (manca \"->\")", " (missing \"->\")"));
                    continue;
                }
                Pattern brand = r.safe(line.substring(0, arrow).trim());
                Pattern channel = r.safe(line.substring(arrow + 2).trim());
                if (brand != null && channel != null) {
                    r.loaders.add(new Pattern[]{brand, channel});
                }
            }
        }
        return r;
    }

    public boolean isStrict() {
        return strict;
    }

    public List<String> getErrors() {
        return errors;
    }

    public boolean ignored(String channel) {
        return any(ignored, channel);
    }

    public boolean isVanilla(String brand) {
        return brand != null && any(vanilla, brand);
    }

    private boolean on(String rule, Strength strength) {
        return !off.contains(rule) && (strength != Strength.DEBOLE || strict);
    }

    // ------------------------------------------------------------------ the rules

    /** At decision time (1-2 s after the end of the configuration phase). */
    public List<Finding> evaluate(ChannelSession s, Context ctx) {
        List<Finding> out = new ArrayList<>(2);
        if (ctx != null && ctx.bedrockUuid) {
            if (on("fakeBedrock", Strength.FORTE) && Boolean.FALSE.equals(ctx.floodgate)) {
                out.add(new Finding("fakeBedrock", Strength.FORTE,
                        dev.prisma.ac.gui.Lang.t("UUID da Bedrock, ma Floodgate non lo conosce: si finge Bedrock (molti check li escludono)", "Bedrock UUID, but Floodgate does not know it: faking Bedrock (many checks exclude Bedrock players)")));
            }
            return out; // Bedrock (Geyser): excluded from the rest
        }
        String brand = s.getBrand();
        List<String> channels = s.channels(this::ignored);
        if (on("knownCheat", Strength.FORTE)) {
            List<String> bad = new ArrayList<>(2);
            if (brand != null && any(deniedBrands, brand)) {
                bad.add("brand " + brand);
            }
            for (String c : channels) {
                if (any(deniedChannels, c) && bad.size() < 4) {
                    bad.add(dev.prisma.ac.gui.Lang.t("canale ", "channel ") + c);
                }
            }
            if (!bad.isEmpty()) {
                out.add(new Finding("knownCheat", Strength.FORTE, dev.prisma.ac.gui.Lang.t("client di cheat noto: ", "known cheat client: ") + String.join(", ", bad)));
            }
        }
        if (on("vanillaWithChannels", Strength.FORTE) && isVanilla(brand) && !channels.isEmpty()) {
            out.add(new Finding("vanillaWithChannels", Strength.FORTE, "brand \"" + brand + dev.prisma.ac.gui.Lang.t("\" ma registra ", "\" but registers ")
                    + channels.size() + dev.prisma.ac.gui.Lang.t(" canali (", " channels (") + head(channels, 4) + dev.prisma.ac.gui.Lang.t("): un client vanilla non ne registra", "): a vanilla client registers none")));
        }
        if (on("noBrand", Strength.MEDIA) && brand == null) {
            out.add(new Finding("noBrand", Strength.MEDIA, dev.prisma.ac.gui.Lang.t("nessun brand dichiarato (bot, client strano o proxy)", "no brand declared (bot, odd client or proxy)")));
        }
        if (on("notAllowed", Strength.MEDIA) && brand != null && !allowed.isEmpty() && !any(allowed, brand)) {
            out.add(new Finding("notAllowed", Strength.MEDIA, "brand \"" + brand + dev.prisma.ac.gui.Lang.t("\" non fra quelli permessi", "\" is not among the allowed ones")));
        }
        if (on("loaderWithoutChannels", Strength.DEBOLE) && brand != null) {
            for (Pattern[] l : loaders) {
                if (l[0].matcher(brand).find() && channels.stream().noneMatch(c -> l[1].matcher(c).find())) {
                    out.add(new Finding("loaderWithoutChannels", Strength.DEBOLE, "brand \"" + brand
                            + dev.prisma.ac.gui.Lang.t("\" senza i canali del suo mod loader (Fabric senza Fabric API non ne registra)", "\" without the channels of its mod loader (Fabric without Fabric API registers none)")));
                    break;
                }
            }
        }
        return out;
    }

    /** When the modcheck has finished: brand and channels say vanilla, the sign sees something else. */
    public Finding evaluateModcheck(ChannelSession s, ModcheckView m, Context ctx) {
        if (m == null || !m.anything() || !on("modcheckMismatch", Strength.FORTE)
                || ctx != null && ctx.bedrockUuid) {
            return null;
        }
        String brand = s.getBrand();
        if (!isVanilla(brand) || !s.channels(this::ignored).isEmpty()) {
            return null; // the client is not pretending to be vanilla: the modcheck alone is enough
        }
        return new Finding("modcheckMismatch", Strength.FORTE, "brand \"" + brand
                + dev.prisma.ac.gui.Lang.t("\" senza canali, ma il modcheck vede: ", "\" without channels, but the modcheck sees: ") + m.describe() + dev.prisma.ac.gui.Lang.t(" (una protezione nasconde la mod)", " (a protection is hiding the mod)"));
    }

    /** After the decision: what has changed (only in strict mode). */
    public Finding evaluateChanges(ChannelSession s, Context ctx) {
        if (!on("changedMidGame", Strength.DEBOLE) || ctx != null && ctx.bedrockUuid) {
            return null;
        }
        List<String> what = new ArrayList<>(2);
        if (s.getBrandChange() != null) {
            what.add("brand " + s.getBrandChange());
        }
        List<String> late = new ArrayList<>();
        for (String c : s.getLateChannels()) {
            if (!ignored(c)) {
                late.add(c);
            }
        }
        if (!late.isEmpty()) {
            what.add(dev.prisma.ac.gui.Lang.t("canali nuovi ", "new channels ") + head(late, 4));
        }
        return what.isEmpty() ? null : new Finding("changedMidGame", Strength.DEBOLE,
                dev.prisma.ac.gui.Lang.t("cambiato dopo l'ingresso: ", "changed after joining: ") + String.join(", ", what) + dev.prisma.ac.gui.Lang.t(" (alcune mod registrano tardi)", " (some mods register late)"));
    }

    // ------------------------------------------------------------------ expressions

    private List<Pattern> patterns(List<String> raw) {
        List<Pattern> out = new ArrayList<>(raw.size());
        for (String r : raw) {
            Pattern p = safe(r);
            if (p != null) {
                out.add(p);
            }
        }
        return out;
    }

    private Pattern safe(String regex) {
        try {
            return compile(regex);
        } catch (PatternSyntaxException bad) {
            errors.add(regex + " (" + bad.getDescription() + ")");
            return null;
        }
    }

    private static Pattern compile(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    private static List<Pattern> list(String... regex) {
        List<Pattern> out = new ArrayList<>(regex.length);
        for (String r : regex) {
            out.add(compile(r));
        }
        return out;
    }

    private static boolean any(List<Pattern> patterns, String value) {
        if (value == null) {
            return false;
        }
        for (Pattern p : patterns) {
            if (p.matcher(value).find()) {
                return true;
            }
        }
        return false;
    }

    private static String head(List<String> items, int n) {
        return items.size() <= n ? String.join(", ", items)
                : String.join(", ", items.subList(0, n)) + dev.prisma.ac.gui.Lang.t(" e altri ", " plus ") + (items.size() - n);
    }
}
