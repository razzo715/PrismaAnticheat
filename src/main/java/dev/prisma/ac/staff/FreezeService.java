package dev.prisma.ac.staff;

import dev.prisma.ac.PrismaPlugin;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Freeze for hack checks: {@code /freeze <player>} locks them in
 * place (they can only turn their head and write in chat) until the staff
 * releases them with the same command.
 *
 * The frozen player does not move, does not break, does not place, does not use
 * items, does not open the inventory, does not drop items, does not hit and is not
 * hit, does not use commands (except those in {@code allowedCommands},
 * for example /msg). If they quit during the check the staff is notified and,
 * with {@code banOnQuit}, they are banned with the chosen reason.
 */
public final class FreezeService implements CommandExecutor, TabCompleter, Listener {

    private final PrismaPlugin plugin;
    /** player -> who froze them */
    private final Map<UUID, String> frozen = new ConcurrentHashMap<>();
    /** frozen players removed from the server (ban, staff kick): their quitting is not an escape */
    private final java.util.Set<UUID> kicked = ConcurrentHashMap.newKeySet();
    private volatile String message = dev.prisma.ac.gui.Lang.t("&c&lSEI STATO FERMATO DALLO STAFF|&7Non uscire dal server: e' un controllo. Rispondi allo staff in chat.", "&c&lYOU HAVE BEEN FROZEN BY STAFF|&7Do not leave the server: this is a check. Answer the staff in chat.");
    private volatile List<String> allowedCommands = List.of("msg", "tell", "r", "w", "reply");
    private volatile boolean banOnQuit;
    private volatile String quitDuration = "perm";
    private volatile String quitReason = dev.prisma.ac.gui.Lang.t("Uscito durante un controllo dello staff", "Left during a staff check");

    public FreezeService(PrismaPlugin plugin) {
        this.plugin = plugin;
    }

    public void load(FileConfiguration config) {
        message = config.getString("freeze.message", message);
        List<String> list = config.getStringList("freeze.allowedCommands");
        allowedCommands = config.isSet("freeze.allowedCommands") ? list : allowedCommands;
        banOnQuit = config.getBoolean("freeze.banOnQuit", false);
        quitDuration = config.getString("freeze.banOnQuitDuration", "perm");
        quitReason = config.getString("freeze.banOnQuitReason", quitReason);
    }

    public void enable() {
        Bukkit.getScheduler().runTaskTimer(plugin, () -> remind(), 40L, 100L);
    }

    public boolean isFrozen(Player player) {
        return frozen.containsKey(player.getUniqueId());
    }

    /** Freezes or releases. @return true if now frozen. */
    public boolean toggle(Player target, String staff) {
        if (frozen.remove(target.getUniqueId()) != null) {
            target.sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&a&lSei libero. &7Grazie per la collaborazione.", "&a&lYou are free. &7Thanks for your cooperation.")));
            target.sendTitle(Text.color(dev.prisma.ac.gui.Lang.t("&aLibero", "&aFree")), "", 5, 30, 10);
            notifyStaff("&f" + target.getName() + dev.prisma.ac.gui.Lang.t(" &7sbloccato da &f", " &7released by &f") + staff);
            Audit.log(staff, dev.prisma.ac.log.StaffAudit.UNFREEZE, target.getName(), "");
            return false;
        }
        frozen.put(target.getUniqueId(), staff);
        if (target.isInsideVehicle()) {
            target.leaveVehicle(); // on a horse or in a boat they would move anyway
        }
        remind(target);
        notifyStaff("&f" + target.getName() + dev.prisma.ac.gui.Lang.t(" &cbloccato &7da &f", " &cfrozen &7by &f") + staff + " &8(/"
                + StaffCommandLabels.label("pfreeze") + " " + target.getName() + dev.prisma.ac.gui.Lang.t(" per liberarlo)", " to release them)"));
        Audit.log(staff, dev.prisma.ac.log.StaffAudit.FREEZE, target.getName(), "");
        return true;
    }

    private void remind() {
        for (UUID uuid : frozen.keySet()) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) {
                remind(player);
            }
        }
    }

    private void remind(Player player) {
        String[] lines = message.split("\\|", 2);
        for (String line : message.split("\\|")) {
            player.sendMessage(Text.color(line));
        }
        player.sendTitle(Text.color(lines[0]), lines.length > 1 ? Text.color(lines[1]) : "", 0, 110, 10);
    }

    private void notifyStaff(String line) {
        String text = Text.color(Text.PREFIX + line);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("prisma.freeze")) {
                player.sendMessage(text);
            }
        }
        plugin.getLogger().info(org.bukkit.ChatColor.stripColor(text));
    }

    // ------------------------------------------------------------------
    // Command
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length < 1) {
            List<String> names = new ArrayList<>();
            for (UUID uuid : frozen.keySet()) {
                Player player = Bukkit.getPlayer(uuid);
                names.add(player != null ? player.getName() : uuid.toString());
            }
            Text.send(sender, dev.prisma.ac.gui.Lang.t("&cUso: /", "&cUsage: /") + (label.contains(":") ? label.substring(label.indexOf(':') + 1) : label)
                    + dev.prisma.ac.gui.Lang.t(" <giocatore> &7(di nuovo per liberarlo)", " <player> &7(again to release them)"));
            Text.send(sender, dev.prisma.ac.gui.Lang.t("&7Bloccati ora: &f", "&7Currently frozen: &f") + (names.isEmpty() ? dev.prisma.ac.gui.Lang.t("nessuno", "none") : String.join(", ", names)));
            return true;
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            Text.send(sender, "&c" + args[0] + dev.prisma.ac.gui.Lang.t(" non e' online.", " is not online."));
            return true;
        }
        if (!isFrozen(target) && target.hasPermission("prisma.immune")) {
            Text.send(sender, "&c" + target.getName() + dev.prisma.ac.gui.Lang.t(" e' protetto (prisma.immune).", " is protected (prisma.immune)."));
            return true;
        }
        toggle(target, sender instanceof Player ? sender.getName() : "Console");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return Collections.emptyList();
        }
        List<String> names = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) {
                names.add(player.getName());
            }
        }
        return names;
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (frozen.isEmpty() || !isFrozen(event.getPlayer())) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) {
            return;
        }
        // The head can turn; the feet cannot (nor can they fall any lower
        // than the point where they were frozen: no "escape" into the void).
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            Location back = from.clone();
            back.setYaw(to.getYaw());
            back.setPitch(to.getPitch());
            event.setTo(back);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (!frozen.isEmpty() && isFrozen(event.getPlayer())
                && (event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                || event.getCause().name().equals("CHORUS_FRUIT")
                || event.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL
                || event.getCause() == PlayerTeleportEvent.TeleportCause.END_PORTAL)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (frozen.isEmpty() || !isFrozen(event.getPlayer())) {
            return;
        }
        String cmd = event.getMessage().substring(1).split(" ")[0].toLowerCase(Locale.ROOT);
        if (cmd.contains(":")) {
            cmd = cmd.substring(cmd.indexOf(':') + 1);
        }
        if (!allowedCommands.contains(cmd) && !event.getPlayer().hasPermission("prisma.freeze")) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(Text.color(dev.prisma.ac.gui.Lang.t("&cSei fermato: non puoi usare comandi.", "&cYou are frozen: you cannot use commands.")));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        if (!frozen.isEmpty() && isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        cancelIfFrozen(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventory(InventoryClickEvent event) {
        if (!frozen.isEmpty() && event.getWhoClicked() instanceof Player && isFrozen((Player) event.getWhoClicked())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicle(VehicleEnterEvent event) {
        if (!frozen.isEmpty() && event.getEntered() instanceof Player && isFrozen((Player) event.getEntered())) {
            event.setCancelled(true);
        }
    }

    /** Does not hit and is not hit. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (frozen.isEmpty()) {
            return;
        }
        if (event.getEntity() instanceof Player && isFrozen((Player) event.getEntity())) {
            event.setCancelled(true);
            return;
        }
        if (event instanceof EntityDamageByEntityEvent) {
            Entity damager = ((EntityDamageByEntityEvent) event).getDamager();
            if (damager instanceof Projectile && ((Projectile) damager).getShooter() instanceof Entity) {
                damager = (Entity) ((Projectile) damager).getShooter();
            }
            if (damager instanceof Player && isFrozen((Player) damager)) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (isFrozen(event.getPlayer())) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> remind(event.getPlayer()), 20L);
            notifyStaff("&f" + event.getPlayer().getName() + dev.prisma.ac.gui.Lang.t(" &7e' rientrato ed e' ancora bloccato.", " &7rejoined and is still frozen."));
        }
    }

    /** Removed from the server (ban or staff kick): not running away. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKick(PlayerKickEvent event) {
        if (!frozen.isEmpty() && isFrozen(event.getPlayer())) {
            kicked.add(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        boolean wasKicked = kicked.remove(player.getUniqueId());
        String by = frozen.get(player.getUniqueId());
        if (by == null) {
            return;
        }
        if (wasKicked) {
            frozen.remove(player.getUniqueId());
            notifyStaff("&f" + player.getName() + dev.prisma.ac.gui.Lang.t(" &7espulso dal server: freeze tolto.", " &7kicked from the server: freeze removed."));
            return;
        }
        notifyStaff("&c" + player.getName() + dev.prisma.ac.gui.Lang.t(" e' USCITO mentre era bloccato &8(da ", " LEFT while frozen &8(by ") + by + ")");
        if (banOnQuit) {
            frozen.remove(player.getUniqueId());
            String name = player.getName();
            long duration = Math.max(0L, Text.parseDuration(quitDuration));
            // on the next tick: during the quit the player still shows as online
            Bukkit.getScheduler().runTask(plugin, () -> {
                String error = plugin.getStaff().getPunishments().ban(name, quitReason, duration,
                        "PrismaAC (freeze)", "freeze");
                if (error != null) {
                    plugin.getLogger().warning(dev.prisma.ac.gui.Lang.t("Ban per uscita dal freeze non riuscito: ", "Ban for leaving while frozen failed: ") + error);
                }
            });
        }
    }

    private void cancelIfFrozen(Player player, org.bukkit.event.Cancellable event) {
        if (!frozen.isEmpty() && isFrozen(player)) {
            event.setCancelled(true);
        }
    }
}
