package sim;

import dev.prisma.ac.staff.BanwaveQueue;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.List;
import java.util.UUID;

/**
 * Tests of the banwave queue ({@link BanwaveQueue}) without a server: no
 * duplicates, removal by name or UUID, saving and reloading of
 * banwave.yml, which ladder commands are bans, time of the wave.
 */
public final class BanwaveSim {

    static int failures;

    static void expect(String what, boolean ok, Object detail) {
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-60s %s%n", ok ? "OK" : "ERROR", what, detail == null ? "" : detail);
    }

    public static void main(String[] args) throws Exception {
        long now = 1_790_000_000_000L;
        UUID mario = UUID.randomUUID();
        UUID luigi = UUID.randomUUID();
        UUID peach = UUID.randomUUID();

        BanwaveQueue q = new BanwaveQueue();
        expect("queued (reason)", q.add(BanwaveQueue.Entry.reason(mario, "Mario", "killaura", "Uso di killaura",
                30L * 86_400_000L, "killaura, 12 flag", now)), q.size());
        expect("same UUID: no duplicate", !q.add(BanwaveQueue.Entry.ban(mario, "Mario", "x", 0L, "", now))
                && q.size() == 1, q.size());
        expect("same name (different case): no duplicate",
                !q.add(BanwaveQueue.Entry.ban(UUID.randomUUID(), "mArIo", "x", 0L, "", now)) && q.size() == 1, q.size());
        expect("the first reason stays", "killaura".equals(q.get(mario).reasonId()), q.get(mario).reasonId());
        expect("temporary ban", q.add(BanwaveQueue.Entry.ban(luigi, "Luigi", "Reach", 7L * 86_400_000L,
                "staff: Toad", now + 1)), q.size());
        expect("command", q.add(BanwaveQueue.Entry.command(peach, "Peach", "litebans:ban %player% 30d Fly",
                "scala: 3", now + 2)), q.size());
        expect("entry without a name refused", !q.add(BanwaveQueue.Entry.ban(UUID.randomUUID(), " ", "x", 0L, "", now)),
                q.size());
        expect("find by name", q.findByName("LUIGI") != null && q.contains(null, "peach"), null);

        // saving and reloading
        YamlConfiguration yml = new YamlConfiguration();
        yml.set("prossima", now + 3_600_000L);
        q.save(yml);
        String text = yml.saveToString();
        YamlConfiguration back = new YamlConfiguration();
        back.loadFromString(text);
        BanwaveQueue r = BanwaveQueue.load(back);
        List<BanwaveQueue.Entry> list = r.snapshot();
        expect("reloaded: 3 entries, same order", list.size() == 3 && list.get(0).name().equals("Mario")
                && list.get(1).name().equals("Luigi") && list.get(2).name().equals("Peach"), list.size());
        BanwaveQueue.Entry l = r.get(luigi);
        expect("reloaded: temporary ban intact", l != null && l.kind() == BanwaveQueue.Kind.BAN
                && l.duration() == 7L * 86_400_000L && l.text().equals("Reach") && l.source().equals("staff: Toad")
                && l.added() == now + 1, l == null ? null : l.duration());
        BanwaveQueue.Entry p = r.get(peach);
        expect("reloaded: command intact", p != null && p.kind() == BanwaveQueue.Kind.COMANDO
                && p.command().equals("litebans:ban %player% 30d Fly"), p == null ? null : p.command());
        BanwaveQueue.Entry m = r.get(mario);
        expect("reloaded: reason intact (with fallback text and duration)", m != null
                && m.kind() == BanwaveQueue.Kind.MOTIVO && m.reasonId().equals("killaura")
                && m.text().equals("Uso di killaura") && m.duration() == 30L * 86_400_000L, null);
        expect("time of the wave saved", back.getLong("prossima") == now + 3_600_000L, back.getLong("prossima"));

        // file edited by hand: broken entries skipped, the others remain
        YamlConfiguration hand = new YamlConfiguration();
        hand.loadFromString(text + "  non-un-uuid:\n    nome: Bowser\n    tipo: BAN\n"
                + "  " + UUID.randomUUID() + ":\n    tipo: BAN\n");
        BanwaveQueue h = BanwaveQueue.load(hand);
        expect("broken entries (wrong UUID, no name) skipped", h.size() == 3, h.size());
        expect("empty queue from an empty file", BanwaveQueue.load(new YamlConfiguration()).isEmpty(), null);

        // removal
        expect("remove by name", r.remove(null, "luigi") != null && r.size() == 2, r.size());
        expect("remove by UUID", r.remove(peach, null) != null && r.size() == 1, r.size());
        expect("remove someone who is not there", r.remove(UUID.randomUUID(), "Nessuno") == null && r.size() == 1, r.size());
        q.save(yml);
        r.clear();
        r.save(yml);
        expect("queue cleared and saved empty", BanwaveQueue.load(yml).isEmpty(), null);

        // which ladder commands go into the queue
        String[][] cmds = {
                {"ban %player% Cheating", "si"}, {"/tempban %player% 7d x", "si"}, {"litebans:ban %player%", "si"},
                {"ipban %player%", "si"}, {"banip %player%", "si"}, {"essentials:tempban %player% 1d", "si"},
                {"kick %player% x", "no"}, {"unban %player%", "no"}, {"pardon %player%", "no"},
                {"warn %player% x", "no"}, {"", "no"}, {"say ban", "no"},
                {"banwave add %player%", "no"}, {"prismaac:banwave add %player%", "no"}};
        boolean allOk = true;
        StringBuilder wrong = new StringBuilder();
        for (String[] c : cmds) {
            boolean expected = c[1].equals("si");
            if (BanwaveQueue.looksLikeBan(c[0]) != expected) {
                allOk = false;
                wrong.append('[').append(c[0]).append("] ");
            }
        }
        expect("only ban commands go into the queue (kick, unban, warn, banwave not)", allOk, wrong);

        // time and keys
        expect("wave in 60 minutes", BanwaveQueue.nextRun(now, 60) == now + 3_600_000L, null);
        expect("0 minutes = only on command", BanwaveQueue.nextRun(now, 0) == 0L, null);
        expect("offline key stable and lower case", BanwaveQueue.offlineKey("Mario")
                .equals(BanwaveQueue.offlineKey("mario")), BanwaveQueue.offlineKey("Mario"));

        System.out.println(failures == 0 ? "BANWAVE: ALL TESTS PASSED" : "BANWAVE: " + failures + " ERRORS");
        if (failures > 0) {
            System.exit(1);
        }
    }
}
