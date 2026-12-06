package dev.prisma.ac.gui.menu;

import dev.prisma.ac.PrismaPlugin;
import dev.prisma.ac.gui.Items;
import dev.prisma.ac.gui.Menu;
import dev.prisma.ac.staff.ConfigEditor;
import dev.prisma.ac.staff.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.List;

/** Discord: webhook, what to send, test. */
public final class DiscordMenu extends Menu {

    private final Menu parent;

    public DiscordMenu(PrismaPlugin plugin, Player viewer, Menu parent) {
        super(plugin, viewer);
        this.parent = parent;
    }

    @Override
    protected String title() {
        return "&8Discord";
    }

    @Override
    protected int rows() {
        return 3;
    }

    @Override
    protected void build() {
        ConfigEditor editor = plugin.getStaff().getEditor();
        String url = editor.getString("discord.webhook", "");
        boolean on = editor.getBoolean("discord.enabled", false);

        set(10, Items.toggle(on, "Discord", List.of(
                url.isBlank() ? dev.prisma.ac.gui.Lang.t("&cPrima incolla il webhook (qui accanto).", "&cPaste the webhook first (next to this).") : dev.prisma.ac.gui.Lang.t("&7Webhook impostato.", "&7Webhook set."))), click -> {
            editor.set("discord.enabled", !on);
            editor.saveAndApply();
            redraw();
        });

        set(11, Items.of("NAME_TAG", "&bWebhook",
                url.isBlank() ? dev.prisma.ac.gui.Lang.t("&cNon impostato", "&cNot set") : "&7..." + url.substring(Math.max(0, url.length() - 12)),
                "",
                dev.prisma.ac.gui.Lang.t("&7Su Discord: Impostazioni del canale ->", "&7On Discord: Channel settings ->"),
                dev.prisma.ac.gui.Lang.t("&7Integrazioni -> Webhook -> Copia URL.", "&7Integrations -> Webhooks -> Copy Webhook URL."),
                dev.prisma.ac.gui.Lang.t("&7Poi incollalo in chat.", "&7Then paste it in chat."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: incolla   &eQ: cancella", "&eClick: paste   &eQ: clear")), click -> {
            if (click == ClickType.DROP || click == ClickType.CONTROL_DROP) {
                editor.set("discord.webhook", "");
                editor.set("discord.enabled", false);
                editor.saveAndApply();
                redraw();
                return;
            }
            chat().ask(viewer, dev.prisma.ac.gui.Lang.t("Incolla l'URL del webhook (https://discord.com/api/webhooks/...)", "Paste the webhook URL (https://discord.com/api/webhooks/...)"), text -> {
                String value = text.trim();
                if (!value.startsWith("https://")) {
                    viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cNon sembra un URL di webhook.", "&cThat does not look like a webhook URL.")));
                } else {
                    editor.set("discord.webhook", value);
                    editor.set("discord.enabled", true);
                    editor.saveAndApply();
                    viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&aWebhook salvato. Premi Prova per controllare.", "&aWebhook saved. Press Test to check it.")));
                }
                open();
            }, this::open);
        });

        toggle(12, "discord.alerts", true, "Alert", dev.prisma.ac.gui.Lang.t("&7Un messaggio per ogni flag (al massimo", "&7One message per flag (at most"),
                dev.prisma.ac.gui.Lang.t("&7uno ogni pausa per giocatore e check).", "&7one per cooldown for each player and check)."));
        toggle(13, "discord.punishments", true, dev.prisma.ac.gui.Lang.t("Punizioni", "Punishments"), dev.prisma.ac.gui.Lang.t("&7Ban, kick, avvisi e sban.", "&7Bans, kicks, warnings and unbans."));
        toggle(14, "discord.staffChat", false, dev.prisma.ac.gui.Lang.t("Chat staff", "Staff chat"), dev.prisma.ac.gui.Lang.t("&7Anche i messaggi della chat staff.", "&7Staff chat messages too."));

        double cooldown = editor.getDouble("discord.alertCooldownSeconds", 30);
        set(15, Items.of("CLOCK", dev.prisma.ac.gui.Lang.t("&bPausa fra alert uguali", "&bCooldown between identical alerts"),
                "&7" + Text.number(cooldown) + dev.prisma.ac.gui.Lang.t(" secondi (stesso giocatore e check)", " seconds (same player and check)"),
                "",
                dev.prisma.ac.gui.Lang.t("&aSinistro: +10   &cDestro: -10", "&aLeft: +10   &cRight: -10")), click -> {
            editor.set("discord.alertCooldownSeconds", Math.max(0, cooldown + (click.isRightClick() ? -10 : 10)));
            editor.saveAndApply();
            redraw();
        });

        set(16, Items.of("LIGHTNING_ROD", dev.prisma.ac.gui.Lang.t("&bProva", "&bTest"),
                dev.prisma.ac.gui.Lang.t("&7Manda un messaggio di prova sul canale.", "&7Sends a test message to the channel."),
                "",
                dev.prisma.ac.gui.Lang.t("&eClick: manda", "&eClick: send")), click -> {
            if (!plugin.getStaff().getDiscord().isEnabled()) {
                viewer.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cDiscord e' spento o manca il webhook.", "&cDiscord is off or the webhook is missing.")));
                return;
            }
            plugin.getStaff().getDiscord().info(dev.prisma.ac.gui.Lang.t(":white_check_mark: Prova da **", ":white_check_mark: Test from **") + viewer.getName()
                    + dev.prisma.ac.gui.Lang.t("**: PrismaAC e' collegato.", "**: PrismaAC is connected."));
            viewer.sendMessage(Text.color(Text.PREFIX + dev.prisma.ac.gui.Lang.t("&7Messaggio mandato: controlla il canale.", "&7Message sent: check the channel.")));
        });

        back(18, parent);
        fillEmpty();
    }

    private void toggle(int slot, String path, boolean def, String name, String... lore) {
        ConfigEditor editor = plugin.getStaff().getEditor();
        boolean on = editor.getBoolean(path, def);
        set(slot, Items.toggle(on, name, List.of(lore)), click -> {
            editor.set(path, !on);
            editor.saveAndApply();
            redraw();
        });
    }
}
