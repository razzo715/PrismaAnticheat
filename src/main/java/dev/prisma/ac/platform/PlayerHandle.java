package dev.prisma.ac.platform;

/**
 * An online player as the checks need it, on any platform. Every method runs on the server's main thread (the
 * implementations do not hop threads: the caller uses {@link Platform#runSync}).
 */
public interface PlayerHandle {

    boolean isOnline();

    boolean isDead();

    /** The {@code prisma.bypass} permission (or operator level on platforms without permissions). */
    boolean hasBypass();

    boolean isCreativeOrSpectator();

    boolean isFlying();

    boolean isGliding();

    boolean isInsideVehicle();

    boolean canFly();

    /** The server's ping estimate (ms). */
    int ping();

    /** {x, y, z, yaw, pitch} of the server-side position. */
    double[] location();

    float width();

    float height();

    /** Teleports within the same world; false if the server (or another plugin) refused. */
    boolean teleport(double x, double y, double z, float yaw, float pitch);

    /** true if the point is inside the world border. */
    boolean insideBorder(double x, double z);

    void setVelocity(double x, double y, double z);

    void leaveVehicle();

    void closeInventory();

    float fallDistance();

    void setFallDistance(float blocks);

    // ---- autototem ----

    /** A totem of undying in the offhand. */
    boolean offhandTotem();

    /**
     * Moves the offhand totem into the first free slot of the main inventory (9..35, not the hotbar) and sends
     * the inventory to the client at once.
     * @return the slot, or -1 (no totem or no free slot)
     */
    int stashOffhandTotem();

    /** Removes one totem from {@code slot} (the moved one was used to save the player). */
    void consumeTotem(int slot);

    /** If the offhand is empty and {@code slot} holds a totem, moves it back and sends the inventory. */
    void restoreTotem(int slot);

    // ---- inventory and items ----

    /** Items in the 2x2 crafting grid of the player inventory (0 if another container is open). */
    int craftingGridItems();

    /** The material name of the item being used (upper case, Bukkit style), or null. */
    String itemInUse();
}
