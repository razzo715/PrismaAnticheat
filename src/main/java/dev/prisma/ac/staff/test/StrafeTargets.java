package dev.prisma.ac.staff.test;

import dev.prisma.ac.compat.BukkitBlockWorld;
import dev.prisma.ac.gui.Lang;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * {@code /prisma target}: a real zombie that strafes around the staff member who called it, to try the aim
 * (and the combat checks) without a second player. It is an ordinary server entity: a hit on it goes the normal way
 * (attack packet, EntityDamageByEntityEvent, combat checks, mitigation, recorder) and nothing here touches the
 * damage event.
 *
 * <ul>
 *   <li>adult zombie, no AI, silent, no equipment, not saved with the world, tagged in its data container;</li>
 *   <li>it does not die of normal hits: max health 1024 and a full heal every tick; it does not burn, convert or
 *       drop anything;</li>
 *   <li>the plugin moves it every tick ({@link StrafeMotion}) and turns it toward the owner's eyes; knockback is
 *       undone by the next teleport;</li>
 *   <li>one per staff member; it goes away on stop, timeout, owner quit, death or world change, beyond
 *       {@link #LEASH} blocks and on disable; leftovers with the tag are removed when they load.</li>
 * </ul>
 */
public final class StrafeTargets implements Listener {

    public static final int DEFAULT_SECONDS = 300;
    public static final int MAX_SECONDS = 1800;
    /** Farther than this from the owner the target goes away. */
    static final double LEASH = 16.0;
    /** A zombie's eye height (adult). */
    private static final double EYE = 1.74;
    private static final double MAX_HEALTH = 1024.0;

    private final Plugin plugin;
    private final NamespacedKey key;
    /** The tag of older builds: a target left in the world by one of them is still recognized and removed. */
    private final NamespacedKey oldKey;
    private final Map<UUID, Target> targets = new HashMap<>();
    private BukkitTask task;

    private static final class Target {
        final Zombie entity;
        final BukkitBlockWorld blocks;
        final Random random = new Random();
        /** The max health attribute (null on an API without it: the default 20). */
        final AttributeInstance health;
        StrafeMotion motion;
        int ticksLeft;

        Target(Zombie entity, StrafeMotion motion, int seconds) {
            this.entity = entity;
            this.blocks = new BukkitBlockWorld(entity.getWorld());
            this.motion = motion;
            this.health = maxHealth(entity);
            this.ticksLeft = seconds * 20;
        }
    }

    public StrafeTargets(Plugin plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "target");
        this.oldKey = new NamespacedKey(plugin, "bersaglio");
    }

    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (World world : Bukkit.getWorlds()) {
            for (Zombie zombie : world.getEntitiesByClass(Zombie.class)) {
                if (tagged(zombie)) {
                    zombie.remove(); // left by a crash or a hard stop
                }
            }
        }
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public void disable() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (Target target : targets.values()) {
            target.entity.remove();
        }
        targets.clear();
        HandlerList.unregisterAll(this);
    }

    /** {@code /prisma target [slow|normal|fast] [seconds] | stop}, in any order. */
    public void handle(Player player, String[] args) {
        double speed = StrafeMotion.NORMAL;
        int seconds = DEFAULT_SECONDS;
        for (int i = 1; i < args.length; i++) {
            String word = args[i].toLowerCase(Locale.ROOT);
            if (word.equals("stop") || word.equals("off")) {
                Target old = targets.remove(player.getUniqueId());
                if (old == null) {
                    send(player, Lang.t("&7Nessun bersaglio da togliere.", "&7No target to remove."));
                } else {
                    old.entity.remove();
                    send(player, Lang.t("&eBersaglio tolto.", "&eTarget removed."));
                }
                return;
            }
            double named = speedOf(word);
            if (!Double.isNaN(named)) {
                speed = named;
                continue;
            }
            try {
                seconds = Math.max(1, Math.min(MAX_SECONDS, Integer.parseInt(word)));
            } catch (NumberFormatException notNumber) {
                send(player, Lang.t("&cUso: /prisma bersaglio [lento|normale|veloce] [secondi] | stop",
                        "&cUsage: /prisma target [slow|normal|fast] [seconds] | stop"));
                return;
            }
        }
        World world = player.getWorld();
        if (world.getDifficulty() == Difficulty.PEACEFUL) {
            send(player, Lang.t("&cIn pacifica gli zombie spariscono subito: serve un'altra difficolta'.",
                    "&cOn peaceful zombies vanish at once: another difficulty is needed."));
            return;
        }
        Location feet = player.getLocation();
        Target old = targets.get(player.getUniqueId());
        if (old != null && !old.entity.isValid()) { // killed or removed since the last tick: a new one
            targets.remove(player.getUniqueId());
            old = null;
        }
        StrafeMotion motion = StrafeMotion.spawn(old == null ? new BukkitBlockWorld(world) : old.blocks,
                feet.getX(), feet.getY(), feet.getZ(), feet.getYaw(), speed,
                old == null ? new Random() : old.random);
        if (motion == null) {
            send(player, Lang.t("&cNessun posto libero a 2.8 blocchi da te: spostati in uno spazio aperto.",
                    "&cNo free spot 2.8 blocks from you: move to an open space."));
            return;
        }
        String shown = "&f" + speedName(speed) + "&a, &f" + seconds + "&a s.";
        if (old != null) {
            old.motion = motion;
            old.ticksLeft = seconds * 20;
            old.entity.teleport(facing(player, motion));
            send(player, Lang.t("&aBersaglio spostato davanti a te: ", "&aTarget moved in front of you: ") + shown);
            return;
        }
        Zombie zombie = summon(player, motion);
        if (zombie == null || !zombie.isValid()) {
            send(player, Lang.t("&cIl bersaglio non e' comparso: un altro plugin o una regione blocca lo spawn.",
                    "&cThe target did not appear: another plugin or a region blocks the spawn."));
            return;
        }
        targets.put(player.getUniqueId(), new Target(zombie, motion, seconds));
        send(player, Lang.t("&aBersaglio pronto: ", "&aTarget ready: ") + shown + Lang.t(
                " Colpiscilo: i check lo vedono come un mob vero. &7/prisma bersaglio stop &aper toglierlo.",
                " Hit it: the checks see it as a real mob. &7/prisma target stop &ato remove it."));
    }

    public List<String> tab(String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 2) {
            for (String s : new String[]{Lang.t("lento", "slow"), Lang.t("normale", "normal"),
                    Lang.t("veloce", "fast"), "stop"}) {
                if (s.startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(s);
                }
            }
        } else if (args.length == 3 && !Double.isNaN(speedOf(args[1].toLowerCase(Locale.ROOT)))) {
            for (String s : new String[]{"60", "300", "1800"}) {
                if (s.startsWith(args[2])) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private void tick() {
        Iterator<Map.Entry<UUID, Target>> it = targets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Target> entry = it.next();
            Target target = entry.getValue();
            Player owner = Bukkit.getPlayer(entry.getKey());
            String reason = reasonToStop(owner, target);
            if (reason != null) {
                it.remove();
                target.entity.remove();
                if (owner != null && !reason.isEmpty()) {
                    send(owner, reason);
                }
                continue;
            }
            Location feet = owner.getLocation();
            target.motion.tick(target.blocks, feet.getX(), feet.getZ(), target.random);
            target.entity.teleport(facing(owner, target.motion));
            target.entity.setVelocity(new Vector());
            target.entity.setFallDistance(0f);
            target.entity.setFireTicks(0);
            target.entity.setHealth(target.health == null ? 20.0 : target.health.getValue());
        }
    }

    /** Why the target must go now (empty: silently), or null if it stays. */
    private static String reasonToStop(Player owner, Target target) {
        if (owner == null || !owner.isOnline()) {
            return "";
        }
        if (!target.entity.isValid()) {
            return Lang.t("&eIl bersaglio e' sparito (ucciso o rimosso).", "&eThe target is gone (killed or removed).");
        }
        if (!owner.getWorld().equals(target.entity.getWorld())) {
            return Lang.t("&eHai cambiato mondo: bersaglio tolto.", "&eYou changed world: target removed.");
        }
        if (owner.getLocation().distanceSquared(target.entity.getLocation()) > LEASH * LEASH) {
            return Lang.t("&eTi sei allontanato oltre 16 blocchi: bersaglio tolto.",
                    "&eYou went more than 16 blocks away: target removed.");
        }
        if (--target.ticksLeft <= 0) {
            return Lang.t("&eTempo scaduto: bersaglio tolto.", "&eTime is up: target removed.");
        }
        return null;
    }

    private Zombie summon(Player owner, StrafeMotion motion) {
        World world = owner.getWorld();
        return world.spawn(facing(owner, motion), Zombie.class, false, zombie -> {
            zombie.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
            zombie.setAdult();
            zombie.setAI(false);
            zombie.setSilent(true);
            zombie.setPersistent(false);
            zombie.setRemoveWhenFarAway(false);
            zombie.setCanPickupItems(false);
            zombie.setCollidable(false);
            EntityEquipment equipment = zombie.getEquipment();
            if (equipment != null) {
                equipment.clear();
            }
            raiseHealth(zombie);
        });
    }

    /** Max health 1024, so no single hit kills it before the next full heal. */
    private static void raiseHealth(Zombie zombie) {
        AttributeInstance instance = maxHealth(zombie);
        if (instance != null) {
            instance.setBaseValue(MAX_HEALTH);
            zombie.setHealth(instance.getValue());
        }
    }

    private static AttributeInstance maxHealth(Zombie zombie) {
        try {
            Attribute attribute = org.bukkit.Registry.ATTRIBUTE.get(NamespacedKey.minecraft("max_health"));
            if (attribute == null) { // 1.21.0-1.21.1: the old name
                attribute = org.bukkit.Registry.ATTRIBUTE.get(NamespacedKey.minecraft("generic.max_health"));
            }
            return attribute == null ? null : zombie.getAttribute(attribute);
        } catch (Throwable older) {
            return null; // an API without the registry: the default health and the heal every tick
        }
    }

    /** The target's spot, turned toward the owner's eyes. */
    private static Location facing(Player owner, StrafeMotion motion) {
        Location eye = owner.getEyeLocation();
        float[] look = StrafeMotion.look(motion.x(), motion.y() + EYE, motion.z(), eye.getX(), eye.getY(),
                eye.getZ());
        return new Location(owner.getWorld(), motion.x(), motion.y(), motion.z(), look[0], look[1]);
    }

    private static double speedOf(String word) {
        switch (word) {
            case "lento":
            case "slow":
                return StrafeMotion.SLOW;
            case "normale":
            case "normal":
                return StrafeMotion.NORMAL;
            case "veloce":
            case "fast":
                return StrafeMotion.FAST;
            default:
                return Double.NaN;
        }
    }

    private static String speedName(double speed) {
        if (speed == StrafeMotion.SLOW) {
            return Lang.t("lento", "slow");
        }
        return speed == StrafeMotion.FAST ? Lang.t("veloce", "fast") : Lang.t("normale", "normal");
    }

    private boolean tagged(Entity entity) {
        return entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE)
                || entity.getPersistentDataContainer().has(oldKey, PersistentDataType.BYTE);
    }

    private boolean tracked(Entity entity) {
        for (Target target : targets.values()) {
            if (target.entity.equals(entity)) {
                return true;
            }
        }
        return false;
    }

    private void removeOf(Player owner, String message) {
        Target old = targets.remove(owner.getUniqueId());
        if (old != null) {
            old.entity.remove();
            if (message != null) {
                send(owner, message);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onCombust(EntityCombustEvent event) {
        if (tagged(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTransform(EntityTransformEvent event) {
        if (tagged(event.getEntity())) {
            event.setCancelled(true); // no drowned in water
        }
    }

    @EventHandler
    public void onDeath(EntityDeathEvent event) {
        if (tagged(event.getEntity())) {
            event.getDrops().clear();
            event.setDroppedExp(0);
        }
    }

    @EventHandler
    public void onLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (tagged(entity) && !tracked(entity)) {
                entity.remove();
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        removeOf(event.getPlayer(), null);
    }

    @EventHandler
    public void onOwnerDeath(PlayerDeathEvent event) {
        removeOf(event.getEntity(), Lang.t("&eSei morto: bersaglio tolto.", "&eYou died: target removed."));
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        removeOf(event.getPlayer(), Lang.t("&eHai cambiato mondo: bersaglio tolto.",
                "&eYou changed world: target removed."));
    }

    private static void send(Player player, String message) {
        player.sendMessage(ChatColor.translateAlternateColorCodes('&', message));
    }
}
