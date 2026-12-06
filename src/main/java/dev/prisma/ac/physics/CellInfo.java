package dev.prisma.ac.physics;

/**
 * 0.12.1: a block as the client's physics sees it.
 *
 * The collision boxes are the block's real ones in that state (relative to its corner, 6 numbers per
 * box: minX minY minZ maxX maxY maxZ), taken from the server (Paper) and not written by hand: stairs, slabs,
 * fences, walls, snow layers, anvils, bells... all exact. On top of that the friction (ice 0.98,
 * blue ice 0.989, slime 0.8), the speed factor (soul sand and honey 0.4), the jump factor
 * (honey 0.5), the liquid inside (type, amount, whether it is falling) and what the block does to whoever
 * touches it (ladders, cobwebs, bushes, powder snow, honey, slime, beds).
 *
 * Phase 2 (0.12.1): still liquids, ladders and vines, cobwebs, berry bushes, powder snow without
 * leather boots, honey, slime, beds and soul sand are in the exact engine. Scaffolding too, when its state is
 * known ({@link #SCAFFOLDING}: {@link PlayerPhysics} builds its shape from who touches it). Still left out
 * ({@link #OUT_OF_MODEL}): the other shapes that depend on who touches them (pointed dripstone, moving pistons, big
 * dripleaf, bamboo, scaffolding whose state is unknown), unloaded chunks and bubble columns as other readers see
 * them; liquid currents are recognized by {@link PlayerPhysics}. A bubble column whose direction is known
 * ({@link #BUBBLE_UP}, {@link #BUBBLE_DOWN}) is in the player's exact engine through its own view of the snapshot
 * ({@link CollisionSnapshot#bubbleView}), which drops {@link #BUBBLE} from it.
 *
 * Instances are shared (one per block state): two snapshots are compared by identity.
 */
public final class CellInfo {

    /** There is a liquid in the cell (water, lava, water plants, blocks with water inside). */
    public static final int FLUID = 1;
    /** Ladders, vines, scaffolding (BlockTags.CLIMBABLE). */
    public static final int CLIMBABLE = 2;
    /** Cobwebs, berry bushes, powder snow: they trap whoever is inside (Entity.makeStuckInBlock). */
    public static final int STUCK = 4;
    /** Honey: reduced speed and jump, sliding down the sides. */
    public static final int HONEY = 8;
    /** Slime and beds (and, from 26.3, the shelf mushroom): they bounce. */
    public static final int BOUNCE = 16;
    /** Soul sand and soul soil (Soul Speed changes the factor). */
    public static final int SOUL = 32;
    /** Shape that depends on who touches it (scaffolding, pointed dripstone, moving pistons, bamboo). */
    public static final int COMPLEX = 64;
    /** Unloaded chunk: what is there is unknown. */
    public static final int UNKNOWN = 128;
    /** Fences, walls, gates (getOnPos treats them separately). */
    public static final int FENCE_LIKE = 256;
    /**
     * 0.12.1 (phase 2): bubble column (pushes up or down: out of model). The player's exact engine replays
     * it when the direction is known, through {@link CollisionSnapshot#bubbleView}.
     */
    public static final int BUBBLE = 512;
    /** 0.12.1 (phase 2): open trapdoor (above a ladder it acts as a ladder). */
    public static final int OPEN_TRAPDOOR = 1024;
    /** 0.12.1 (phase 2): the ladder (for the trapdoor above). */
    public static final int LADDER = 2048;
    /**
     * Scaffolding whose state is known ({@link #scaffolding}): still {@link #COMPLEX} for the other readers, but
     * the player's exact engine replays it, with the shape that depends on who touches it
     * (ScaffoldingBlock.getCollisionShape). {@link #boxes} holds the full shape (the top and the four legs).
     */
    public static final int SCAFFOLDING = 4096;
    /**
     * a lava source with no lava above it, as a strider sees it (LiquidBlock.getCollisionShape): the
     * half-block floor (STABLE_SHAPE) when the strider's feet are above its top, nothing otherwise. Only in the
     * strider's view of a snapshot ({@link CollisionSnapshot#striderView}); {@link #boxes} stays empty.
     */
    public static final int LAVA_FLOOR = 8192;
    /**
     * a bubble column that pulls down (BubbleColumnBlock.DRAG_DOWN true: over magma). Set on the
     * {@link #BUBBLE} cell when the block source knows the direction; the player's view keeps it without BUBBLE.
     */
    public static final int BUBBLE_DOWN = 16384;
    /** a bubble column that pushes up (DRAG_DOWN false: over soul sand). As {@link #BUBBLE_DOWN}. */
    public static final int BUBBLE_UP = 32768;

    /** What the exact engine cannot reproduce yet. */
    public static final int OUT_OF_MODEL = COMPLEX | UNKNOWN | BUBBLE;

    /** Liquid of the cell. */
    public static final int NO_FLUID = 0;
    public static final int WATER_FLUID = 1;
    public static final int LAVA_FLUID = 2;

    /** What traps (STUCK). */
    public static final int STUCK_WEB = 1;
    public static final int STUCK_BERRY = 2;
    public static final int STUCK_POWDER = 3;

    public static final double[] NO_BOXES = new double[0];
    public static final CellInfo AIR = new CellInfo("AIR", NO_BOXES, 0.6F, 1.0F, 1.0F, 0);
    public static final CellInfo UNLOADED = new CellInfo("?", NO_BOXES, 0.6F, 1.0F, 1.0F, UNKNOWN);
    public static final CellInfo FULL = new CellInfo("FULL", new double[]{0, 0, 0, 1, 1, 1}, 0.6F, 1.0F, 1.0F, 0);

    public final String name;
    /** 6 numbers per box, relative to the block's corner. */
    public final double[] boxes;
    /** The distinct Y values of the boxes, ascending (for the candidate steps). */
    public final double[] yCoords;
    public final float friction;
    public final float speedFactor;
    public final float jumpFactor;
    public final int flags;
    /** 0.12.1 (phase 2): {@link #NO_FLUID}, {@link #WATER_FLUID} or {@link #LAVA_FLUID}. */
    public final int fluid;
    /** 0.12.1 (phase 2): FluidState.getAmount (8 = source or falling liquid, 1..7 flowing). */
    public final int fluidAmount;
    /** 0.12.1 (phase 2): falling liquid (FlowingFluid.FALLING). */
    public final boolean fluidFalling;
    /** 0.12.1 (phase 2): what traps ({@link #STUCK_WEB}...), 0 nothing. */
    public final int stuck;
    /** 0.12.1 (phase 2): the block is water or a bubble column (getBlockSpeedFactor does not look below). */
    public final boolean waterBlock;
    /** 0.12.1 (phase 2): bed (bounce 0.66) instead of slime (full bounce). */
    public final boolean bed;
    /**
     * 0.12.1 (26.2+): Block.getBounceRestitution, used by the 26.2 bounce (Entity.restituteMovementAfterCollisions):
     * slime 1, beds 0.75 (0.66 before 26.2), shelf mushroom 0.75 (26.3), 0 for the others.
     */
    public final float bounceRestitution;
    /** 0.12.1: the 26.3 shelf mushroom (it bounces only for 26.3+ clients). */
    public final boolean shelfMushroom;
    /** 0.12.1 (phase 2): the collision shape is a full cube (blocksMotion certain, for the currents). */
    public final boolean fullCube;
    /**
     * no collision, yet BlockState.blocksMotion is true (BlockBehaviour.Properties.forceSolidOn): signs,
     * banners, pressure plates, dead corals, sculk vein. A current does not fall through it (FlowingFluid.getFlow).
     */
    public final boolean flowBarrier;
    /**
     * {@link #SCAFFOLDING} hanging in the air (BOTTOM with a distance above 0): from above it also holds its bottom
     * slab (UNSTABLE_SHAPE_BOTTOM) when the full shape does not hold.
     */
    public final boolean scaffoldBottom;
    /**
     * for a block the hand opens and closes (a door, a trapdoor, a fence gate, not iron ones), the cell
     * of its other state (open or closed), else null. Set once by the block source ({@link #linkToggle}).
     */
    public volatile CellInfo toggled;
    /**
     * on a door, where its other half is: +1 above (this is the lower half), -1 below; 0 for anything
     * else. Written before {@link #toggled}.
     */
    public volatile int doorHalf;
    /** the {@link #LAVA_FLOOR} copy of this lava source, made once on demand. */
    private volatile CellInfo lavaFloor;
    /** the {@link #bubbleFree} copy of this bubble column, made once on demand. */
    private volatile CellInfo bubbleFree;

    public CellInfo(String name, double[] boxes, float friction, float speedFactor, float jumpFactor, int flags) {
        this(name, boxes, friction, speedFactor, jumpFactor, flags, NO_FLUID, 0, false, 0, false, false);
    }

    CellInfo(String name, double[] boxes, float friction, float speedFactor, float jumpFactor, int flags,
             int fluid, int fluidAmount, boolean fluidFalling, int stuck, boolean waterBlock, boolean bed) {
        this(name, boxes, friction, speedFactor, jumpFactor, flags, fluid, fluidAmount, fluidFalling, stuck, waterBlock,
                bed, false);
    }

    private CellInfo(String name, double[] boxes, float friction, float speedFactor, float jumpFactor, int flags,
                     int fluid, int fluidAmount, boolean fluidFalling, int stuck, boolean waterBlock, boolean bed,
                     boolean scaffoldBottom) {
        this.name = name;
        this.scaffoldBottom = scaffoldBottom;
        this.boxes = boxes;
        this.friction = friction;
        this.speedFactor = speedFactor;
        this.jumpFactor = jumpFactor;
        this.flags = flags;
        this.fluid = fluid;
        this.fluidAmount = fluidAmount;
        this.fluidFalling = fluidFalling;
        this.stuck = stuck;
        this.waterBlock = waterBlock;
        this.bed = bed;
        this.shelfMushroom = name.equals("SHELF_MUSHROOM");
        this.bounceRestitution = name.equals("SLIME_BLOCK") ? 1.0F : bed || shelfMushroom ? 0.75F : 0.0F;
        java.util.TreeSet<Double> ys = new java.util.TreeSet<>();
        for (int i = 0; i < boxes.length; i += 6) {
            ys.add(boxes[i + 1]);
            ys.add(boxes[i + 4]);
        }
        double[] y = new double[ys.size()];
        int k = 0;
        for (double v : ys) {
            y[k++] = v;
        }
        this.yCoords = y;
        this.fullCube = boxes.length == 6 && boxes[0] == 0.0 && boxes[1] == 0.0 && boxes[2] == 0.0
                && boxes[3] == 1.0 && boxes[4] == 1.0 && boxes[5] == 1.0;
        this.flowBarrier = boxes.length == 0 && (name.endsWith("_SIGN") || name.endsWith("_BANNER")
                || name.endsWith("_PRESSURE_PLATE") || name.startsWith("DEAD_") && name.contains("CORAL")
                || name.equals("SCULK_VEIN"));
    }

    /**
     * {@code a} and {@code b} are the two states of a block the hand opens and closes, {@code half} the
     * door half of both ({@link #doorHalf}, 0 if it is not a door). Both directions; nothing if one is missing or
     * they are the same instance.
     */
    public static void linkToggle(CellInfo a, CellInfo b, int half) {
        if (a == null || b == null || a == b) {
            return;
        }
        a.doorHalf = half;
        b.doorHalf = half;
        a.toggled = b;
        b.toggled = a;
    }

    /**
     * is this a lava source (LiquidBlock LEVEL 0: a full amount that is not falling), the block a strider
     * can stand on?
     */
    public boolean lavaSource() {
        return fluid == LAVA_FLUID && fluidAmount == 8 && !fluidFalling && name.equals("LAVA");
    }

    /** this lava source with {@link #LAVA_FLOOR} (the same instance each time). */
    CellInfo lavaFloor() {
        CellInfo floor = lavaFloor;
        if (floor == null) {
            floor = new CellInfo(name, boxes, friction, speedFactor, jumpFactor, flags | LAVA_FLOOR, fluid, fluidAmount,
                    fluidFalling, stuck, waterBlock, bed, scaffoldBottom);
            lavaFloor = floor;
        }
        return floor;
    }

    /**
     * is this a bubble column whose direction is known ({@link #BUBBLE} with {@link #BUBBLE_UP} or
     * {@link #BUBBLE_DOWN})?
     */
    public boolean knownBubble() {
        return has(BUBBLE) && has(BUBBLE_UP | BUBBLE_DOWN);
    }

    /**
     * this bubble column without {@link #BUBBLE} (the same instance each time): the cell as the player's
     * exact engine sees it, water with {@link #BUBBLE_UP} or {@link #BUBBLE_DOWN} that it pushes with.
     */
    CellInfo bubbleFree() {
        CellInfo free = bubbleFree;
        if (free == null) {
            free = new CellInfo(name, boxes, friction, speedFactor, jumpFactor, flags & ~BUBBLE, fluid, fluidAmount,
                    fluidFalling, stuck, waterBlock, bed, scaffoldBottom);
            bubbleFree = free;
        }
        return free;
    }

    public boolean has(int flag) {
        return (flags & flag) != 0;
    }

    public boolean solid() {
        return boxes.length > 0;
    }

    /** What the player's exact engine cannot replay: {@link #OUT_OF_MODEL}, except scaffolding with its state. */
    public boolean outOfModel() {
        return has(OUT_OF_MODEL) && !has(SCAFFOLDING);
    }

    /** 0.12.1 (phase 2): FluidState.getOwnHeight, the liquid's height without looking above (amount / 9). */
    public float ownHeight() {
        return fluid == NO_FLUID ? 0.0F : fluidAmount / 9.0F;
    }

    /** Friction, factors and reasons from the material name (survives version changes better than constants). */
    public static CellInfo fromName(String name, double[] boxes, boolean waterlogged) {
        return fromName(name, boxes, waterlogged, -1, false);
    }

    /**
     * Scaffolding with its state known: {@code boxes} its full shape as the server gives it (STABLE_SHAPE, the top
     * slab and the four legs, in any split into boxes), {@code hanging} BOTTOM with a distance above 0. A shape that
     * is not that one stays out of model.
     */
    public static CellInfo scaffolding(double[] boxes, boolean waterlogged, boolean hanging) {
        CellInfo base = fromName("SCAFFOLDING", boxes, waterlogged);
        if (!stableScaffold(boxes)) {
            return base;
        }
        return new CellInfo(base.name, base.boxes, base.friction, base.speedFactor, base.jumpFactor,
                base.flags | SCAFFOLDING, base.fluid, base.fluidAmount, base.fluidFalling, base.stuck, base.waterBlock,
                base.bed, hanging);
    }

    /** The edges of ScaffoldingBlock.STABLE_SHAPE: across (x and z) the 2/16 legs, upwards (y) the top from 14/16. */
    private static final double[] SCAFFOLD_ACROSS = {0.0, 0.125, 0.875, 1.0};
    private static final double[] SCAFFOLD_UP = {0.0, 0.875, 1.0};

    /**
     * Is the union of the boxes ScaffoldingBlock.STABLE_SHAPE? Every edge lies on its grid and, of the grid's cells,
     * the whole top layer and only the four corners below it are covered (the server splits the shape into 7 boxes
     * that do not overlap, the bench into 5 that do).
     */
    static boolean stableScaffold(double[] boxes) {
        if (boxes.length == 0 || boxes.length % 6 != 0) {
            return false;
        }
        for (int i = 0; i < boxes.length; i++) {
            if (!onGrid(boxes[i], i % 3 == 1 ? SCAFFOLD_UP : SCAFFOLD_ACROSS)) {
                return false;
            }
        }
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 2; y++) {
                for (int z = 0; z < 3; z++) {
                    double cx = (SCAFFOLD_ACROSS[x] + SCAFFOLD_ACROSS[x + 1]) / 2.0;
                    double cy = (SCAFFOLD_UP[y] + SCAFFOLD_UP[y + 1]) / 2.0;
                    double cz = (SCAFFOLD_ACROSS[z] + SCAFFOLD_ACROSS[z + 1]) / 2.0;
                    boolean covered = false;
                    for (int i = 0; i < boxes.length && !covered; i += 6) {
                        covered = boxes[i] < cx && cx < boxes[i + 3] && boxes[i + 1] < cy && cy < boxes[i + 4]
                                && boxes[i + 2] < cz && cz < boxes[i + 5];
                    }
                    if (covered != (y == 1 || x != 1 && z != 1)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean onGrid(double v, double[] grid) {
        for (double g : grid) {
            if (Math.abs(v - g) < 1.0E-9) {
                return true;
            }
        }
        return false;
    }

    /**
     * 0.12.1 (phase 2): as {@link #fromName(String, double[], boolean)}, with the level of the liquid block
     * ({@code Levelled}: 0 source, 1-7 flowing, 8+ falling; -1 if it is not a liquid block) and whether the block is
     * open (trapdoors).
     */
    public static CellInfo fromName(String name, double[] boxes, boolean waterlogged, int fluidLevel, boolean open) {
        return fromName(name, boxes, waterlogged, fluidLevel, open, -1);
    }

    /**
     * as {@link #fromName(String, double[], boolean, int, boolean)}, with the direction of a bubble column
     * (BubbleColumnBlock.DRAG_DOWN: 1 down, 0 up, -1 unknown or not a bubble column).
     */
    public static CellInfo fromName(String name, double[] boxes, boolean waterlogged, int fluidLevel, boolean open,
                                    int drag) {
        float friction = 0.6F;
        if (name.equals("BLUE_ICE")) {
            friction = 0.989F;
        } else if (name.equals("ICE") || name.equals("PACKED_ICE") || name.equals("FROSTED_ICE")) {
            friction = 0.98F;
        } else if (name.equals("SLIME_BLOCK")) {
            friction = 0.8F;
        }
        float speed = name.equals("SOUL_SAND") || name.equals("HONEY_BLOCK") ? 0.4F : 1.0F;
        float jump = name.equals("HONEY_BLOCK") ? 0.5F : 1.0F;
        int flags = 0;
        int fluid = NO_FLUID;
        int amount = 0;
        boolean falling = false;
        if (name.equals("WATER") || name.equals("LAVA")) {
            fluid = name.equals("WATER") ? WATER_FLUID : LAVA_FLUID;
            // LiquidBlock.getFluidState: level 0 source, 1-7 flowing (amount 8 - level), 8+ falling (8)
            int level = Math.max(0, fluidLevel);
            amount = level == 0 ? 8 : level >= 8 ? 8 : 8 - level;
            falling = level >= 8;
        } else if (waterlogged || name.equals("BUBBLE_COLUMN") || name.equals("KELP") || name.equals("KELP_PLANT")
                || name.equals("SEAGRASS") || name.equals("TALL_SEAGRASS")) {
            // water plants, bubble columns and blocks with water inside: source water
            fluid = WATER_FLUID;
            amount = 8;
        }
        if (fluid != NO_FLUID) {
            flags |= FLUID;
        }
        if (name.equals("BUBBLE_COLUMN")) {
            flags |= BUBBLE;
            // the direction, when the block source knows it
            if (drag == 1) {
                flags |= BUBBLE_DOWN;
            } else if (drag == 0) {
                flags |= BUBBLE_UP;
            }
        }
        if (name.equals("LADDER") || name.equals("VINE") || name.equals("SCAFFOLDING") || name.startsWith("CAVE_VINES")
                || name.startsWith("TWISTING_VINES") || name.startsWith("WEEPING_VINES")) {
            flags |= CLIMBABLE;
        }
        if (name.equals("LADDER")) {
            flags |= LADDER;
        }
        if (open && name.endsWith("_TRAPDOOR")) {
            flags |= OPEN_TRAPDOOR;
        }
        int stuck = 0;
        if (name.equals("COBWEB")) {
            stuck = STUCK_WEB;
        } else if (name.equals("SWEET_BERRY_BUSH")) {
            stuck = STUCK_BERRY;
        } else if (name.equals("POWDER_SNOW")) {
            stuck = STUCK_POWDER;
        }
        if (stuck != 0) {
            flags |= STUCK;
        }
        if (name.equals("HONEY_BLOCK")) {
            flags |= HONEY;
        }
        // 0.12.1: the 26.3 straw bed does not bounce (no bounce restitution), the shelf mushroom does
        boolean bed = name.endsWith("_BED") && !name.equals("STRAW_BED");
        if (name.equals("SLIME_BLOCK") || bed || name.equals("SHELF_MUSHROOM")) {
            flags |= BOUNCE;
        }
        if (name.equals("SOUL_SAND") || name.equals("SOUL_SOIL")) {
            flags |= SOUL;
        }
        // 0.12.1: the 26.2 sulfur spike has the pointed dripstone's offset, dynamic shapes
        if (name.equals("SCAFFOLDING") || name.equals("POINTED_DRIPSTONE") || name.equals("SULFUR_SPIKE")
                || name.equals("MOVING_PISTON") || name.equals("BIG_DRIPLEAF") || name.equals("BAMBOO")) {
            flags |= COMPLEX;
        }
        if (name.endsWith("_FENCE") || name.endsWith("_WALL") || name.endsWith("_FENCE_GATE")) {
            flags |= FENCE_LIKE;
        }
        boolean waterBlock = name.equals("WATER") || name.equals("BUBBLE_COLUMN");
        return new CellInfo(name, boxes, friction, speed, jump, flags, fluid, amount, falling, stuck, waterBlock, bed);
    }
}
