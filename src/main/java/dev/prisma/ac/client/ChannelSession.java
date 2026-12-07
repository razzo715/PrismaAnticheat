package dev.prisma.ac.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 0.12.1: what a client sent in its custom packets, from the start of the connection (configuration
 * phase included). Pure logic, no server: the bench fills it with the same lines as the log.
 *
 * <h3>The sequence</h3>
 * Each packet becomes a line {@code <fase> <canale> <contenuto>}, the same one that ends up in
 * {@code channels.log} and that the bench reads ({@code src/banco/canali}):
 * <pre>
 *   config minecraft:brand fabric
 *   config minecraft:register fabric:registry/sync c:version
 *   play c:version (5 byte)
 * </pre>
 * The brand is the rest of the line (it may contain spaces), the channels are separated by spaces, the other
 * packets only say how many bytes.
 *
 * <h3>The decision</h3>
 * Brand and channels arrive at different moments: it is judged once, shortly after the end of configuration
 * ({@link #decide}). What changes afterwards (different brand, new channels) is noted separately
 * ({@link #changes}). Thread: the packets arrive on the network thread, the decision on the main thread:
 * everything under the lock.
 */
public final class ChannelSession {

    public static final String CONFIG = "config";
    public static final String PLAY = "play";
    private static final int MAX_SEQUENCE = 80;
    private static final int MAX_CHANNELS = 256;

    private final long firstAt;
    private String brand;
    private String brandPhase;
    private final List<String> brands = new ArrayList<>(2);
    private final Set<String> registered = new LinkedHashSet<>();
    private final Set<String> other = new LinkedHashSet<>();
    private final List<String> sequence = new ArrayList<>();
    private int dropped;
    private long configEndAt;
    private boolean decided;
    private String decidedBrand;
    private Set<String> decidedChannels = Collections.emptySet();
    private final List<String> changes = new ArrayList<>(2);
    /** After the decision: different brand ("old -> new") and new channels. */
    private String brandChange;
    private final Set<String> lateChannels = new LinkedHashSet<>();

    public ChannelSession(long firstAt) {
        this.firstAt = firstAt;
    }

    public long getFirstAt() {
        return firstAt;
    }

    // ------------------------------------------------------------------ the packets

    /** A custom packet already read by the network thread (or a line from the bench). */
    public synchronized void brand(String phase, String value, long now) {
        String b = Payloads.cleanBrand(value);
        line(phase + " minecraft:brand " + (b.isEmpty() ? "\"\"" : b));
        if (b.isEmpty()) {
            return;
        }
        if (decided && !b.equals(decidedBrand) && !b.equals(brand)) {
            brandChange = (brand == null ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : brand) + " -> " + b;
            change(dev.prisma.ac.gui.Lang.t("brand cambiato: ", "brand changed: ") + brandChange);
        }
        brand = b;
        brandPhase = phase;
        if (!brands.contains(b) && brands.size() < 4) {
            brands.add(b);
        }
    }

    public synchronized void register(String phase, String channel, List<String> channels, long now) {
        line(phase + " " + channel + " " + String.join(" ", channels));
        for (String c : channels) {
            if (registered.size() >= MAX_CHANNELS) {
                break;
            }
            if (registered.add(c) && decided && !decidedChannels.contains(c)) {
                late(c, dev.prisma.ac.gui.Lang.t("canale registrato dopo: ", "channel registered later: "));
            }
        }
    }

    public synchronized void unregister(String phase, String channel, List<String> channels, long now) {
        line(phase + " " + channel + " " + String.join(" ", channels));
        registered.removeAll(channels);
    }

    public synchronized void other(String phase, String channel, int bytes, long now) {
        String c = Payloads.clean(channel);
        line(phase + " " + c + " (" + bytes + " byte)");
        if (other.size() < MAX_CHANNELS && other.add(c) && decided && !decidedChannels.contains(c)) {
            late(c, dev.prisma.ac.gui.Lang.t("canale usato dopo: ", "channel used later: "));
        }
    }

    /** The client confirmed the end of the configuration phase (1.20.2+). */
    public synchronized void configEnd(long now) {
        if (configEndAt == 0L) {
            configEndAt = now;
            line("config fine");
        }
    }

    private void line(String text) {
        if (sequence.size() < MAX_SEQUENCE) {
            sequence.add(text.length() > 400 ? text.substring(0, 400) + "..." : text);
        } else {
            dropped++;
        }
    }

    private void late(String channel, String what) {
        if (lateChannels.size() < 16) {
            lateChannels.add(channel);
        }
        change(what + channel);
    }

    private void change(String what) {
        if (changes.size() < 8 && !changes.contains(what)) {
            changes.add(what);
        }
    }

    // ------------------------------------------------------------------ the decision

    /** Fixes the current brand and channels: whatever arrives later is a change. */
    public synchronized void decide() {
        if (!decided) {
            decided = true;
            decidedBrand = brand;
            decidedChannels = new LinkedHashSet<>(channels(null));
        }
    }

    public synchronized boolean isDecided() {
        return decided;
    }

    public synchronized long getConfigEndAt() {
        return configEndAt;
    }

    // ------------------------------------------------------------------ reads

    /** The declared brand (the last one), null if it has not arrived. */
    public synchronized String getBrand() {
        return brand;
    }

    public synchronized String getBrandPhase() {
        return brandPhase;
    }

    public synchronized List<String> getBrands() {
        return new ArrayList<>(brands);
    }

    public synchronized List<String> getRegistered() {
        return new ArrayList<>(registered);
    }

    /** The channels used with a packet (not registrations, not brand). */
    public synchronized List<String> getOther() {
        return new ArrayList<>(other);
    }

    /**
     * The channels that matter for the rules: registered plus used, without the ignored ones (proxy). The
     * registration packets themselves do not count, only what they register: the proxy registers its channels
     * on behalf of the client.
     */
    public synchronized List<String> channels(java.util.function.Predicate<String> ignored) {
        LinkedHashSet<String> all = new LinkedHashSet<>(registered);
        all.addAll(other);
        List<String> out = new ArrayList<>(all.size());
        for (String c : all) {
            if (ignored == null || !ignored.test(c)) {
                out.add(c);
            }
        }
        return out;
    }

    public synchronized List<String> getSequence() {
        List<String> out = new ArrayList<>(sequence);
        if (dropped > 0) {
            out.add("# (" + dropped + dev.prisma.ac.gui.Lang.t(" pacchetti in piu' non scritti)", " more packets not written)"));
        }
        return out;
    }

    public synchronized List<String> getChanges() {
        return new ArrayList<>(changes);
    }

    /** The brand change after the decision ("old -> new"), null if there is none. */
    public synchronized String getBrandChange() {
        return brandChange;
    }

    /** The channels registered or used for the first time after the decision. */
    public synchronized List<String> getLateChannels() {
        return new ArrayList<>(lateChannels);
    }
}
