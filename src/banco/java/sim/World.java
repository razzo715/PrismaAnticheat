package sim;

import java.util.ArrayList;
import java.util.List;

/** Test world: a list of collision boxes (blocks and half blocks). */
public final class World {

    public static final class Box {
        public final double minX, minY, minZ, maxX, maxY, maxZ;
        public final String name;

        public Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, String name) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.name = name;
        }

        boolean intersects(double aMinX, double aMinY, double aMinZ, double aMaxX, double aMaxY, double aMaxZ) {
            return aMinX < maxX && aMaxX > minX && aMinY < maxY && aMaxY > minY && aMinZ < maxZ && aMaxZ > minZ;
        }
    }

    public final List<Box> boxes = new ArrayList<>();
    private final java.util.Map<Long, List<Box>> grid = new java.util.HashMap<>();

    private static long cell(int x, int y, int z) {
        return (((long) x & 0x1FFFFF) << 42) | (((long) y & 0x1FFFFF) << 21) | ((long) z & 0x1FFFFF);
    }

    private void index(Box b) {
        for (int x = (int) Math.floor(b.minX); x < Math.ceil(b.maxX); x++) {
            for (int y = (int) Math.floor(b.minY); y < Math.ceil(b.maxY); y++) {
                for (int z = (int) Math.floor(b.minZ); z < Math.ceil(b.maxZ); z++) {
                    grid.computeIfAbsent(cell(x, y, z), k -> new ArrayList<>()).add(b);
                }
            }
        }
    }

    /** Boxes near a region (touched cells, widened by 1). */
    private List<Box> near(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (!(maxX - minX < 4096.0 && maxY - minY < 4096.0 && maxZ - minZ < 4096.0)) {
            // a runaway (or NaN) move: stop the bench with the numbers instead of scanning billions of cells
            throw new IllegalStateException("collision query out of range: " + minX + " " + minY + " " + minZ
                    + " / " + maxX + " " + maxY + " " + maxZ);
        }
        List<Box> out = new ArrayList<>();
        java.util.Set<Box> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int x = (int) Math.floor(minX) - 1; x <= (int) Math.floor(maxX) + 1; x++) {
            for (int y = (int) Math.floor(minY) - 1; y <= (int) Math.floor(maxY) + 1; y++) {
                for (int z = (int) Math.floor(minZ) - 1; z <= (int) Math.floor(maxZ) + 1; z++) {
                    List<Box> list = grid.get(cell(x, y, z));
                    if (list != null) {
                        for (Box b : list) {
                            if (seen.add(b)) {
                                out.add(b);
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    public World floor(int x0, int x1, int z0, int z1, int y, String name) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                block(x, y, z, name);
            }
        }
        return this;
    }

    public World block(int x, int y, int z, String name) {
        add(new Box(x, y, z, x + 1, y + 1, z + 1, name));
        return this;
    }

    public World slab(int x, int y, int z) {
        add(new Box(x, y, z, x + 1, y + 0.5, z + 1, "SLAB"));
        return this;
    }

    /** a closed trapdoor, 3/16 thick, in the bottom or in the top half of the cell. */
    public World trapdoor(int x, int y, int z, boolean top) {
        add(top ? new Box(x, y + 0.8125, z, x + 1, y + 1, z + 1, "OAK_TRAPDOOR")
                : new Box(x, y, z, x + 1, y + 0.1875, z + 1, "OAK_TRAPDOOR"));
        return this;
    }

    /** an open trapdoor: a vertical plate 3/16 thick on the +z face of the cell, as tall as the cell. */
    public World trapdoorOpen(int x, int y, int z) {
        add(new Box(x, y, z + 0.8125, x + 1, y + 1, z + 1, "OAK_TRAPDOOR"));
        return this;
    }

    public World carpet(int x, int y, int z) {
        add(new Box(x, y, z, x + 1, y + 0.0625, z + 1, "CARPET"));
        return this;
    }

    public void add(Box b) {
        boxes.add(b);
        index(b);
    }

    /** 0.12.1: a copy (the client's world, when the client changes blocks before the server). */
    public World copy() {
        World out = new World();
        for (Box b : boxes) {
            out.add(b);
        }
        out.water.addAll(water);
        out.webs.addAll(webs);
        out.lava.addAll(lava);
        out.levels.putAll(levels);
        out.specials.putAll(specials);
        out.scaffolds.putAll(scaffolds);
        out.toggles.putAll(toggles);
        out.bubbles.putAll(bubbles);
        out.bubbleUnknown = bubbleUnknown;
        out.raining = raining;
        out.striderLava = striderLava;
        out.fastLava = fastLava;
        out.fastLavaUnknown = fastLavaUnknown;
        return out;
    }

    /** 0.12.1: removes the boxes lying entirely inside the cell (a dug block); returns them. */
    public List<Box> remove(int x, int y, int z) {
        List<Box> out = new ArrayList<>();
        List<Box> list = grid.get(cell(x, y, z));
        if (list == null) {
            return out;
        }
        for (Box b : new ArrayList<>(list)) {
            if (b.minX >= x && b.maxX <= x + 1 && b.minY >= y && b.maxY <= y + 1 && b.minZ >= z && b.maxZ <= z + 1) {
                list.remove(b);
                boxes.remove(b);
                out.add(b);
            }
        }
        scaffolds.remove(cell(x, y, z));
        if (toggles.remove(cell(x, y, z)) != null) {
            // a gate's box is 1.5 tall, so it does not lie inside the cell
            for (Box b : inCell(x, y, z)) {
                removeBox(b);
                out.add(b);
            }
        }
        return out;
    }

    // ---- doors, trapdoors and fence gates that open and close ----

    /**
     * the state of each cell that opens and closes (a door half, a trapdoor, a gate). Doors: DOOR_CLOSED_LOWER,
     * DOOR_CLOSED_UPPER, DOOR_OPEN_LOWER, DOOR_OPEN_UPPER, and the same with "IRON_" in front (never opened by hand).
     * Trapdoors: TD_BOTTOM, TD_TOP, TD_OPEN, TD_OPEN_TOP. Gates: GATE_CLOSED, GATE_OPEN. A door or a gate with "_X" at
     * the end is turned by 90 degrees (x and z swapped).
     */
    private final java.util.Map<Long, String> toggles = new java.util.HashMap<>();

    /** the cell's open/close state, or null. */
    public String toggleAt(int x, int y, int z) {
        return toggles.get(cell(x, y, z));
    }

    /** the state after a click: open becomes closed and back. */
    public static String toggled(String state) {
        switch (state) {
            case "TD_BOTTOM":
                return "TD_OPEN";
            case "TD_OPEN":
                return "TD_BOTTOM";
            case "TD_TOP":
                return "TD_OPEN_TOP";
            case "TD_OPEN_TOP":
                return "TD_TOP";
            default:
                return state.contains("CLOSED") ? state.replace("CLOSED", "OPEN") : state.replace("OPEN", "CLOSED");
        }
    }

    /** whether the state is open. */
    public static boolean isOpen(String state) {
        return state.contains("OPEN");
    }

    /** a box of the cell, relative (0..1), with x and z swapped when {@code turned}. */
    private void addTurned(int x, int y, int z, boolean turned, double x0, double y0, double z0, double x1, double y1,
                           double z1, String name) {
        if (turned) {
            add(new Box(x + z0, y + y0, z + x0, x + z1, y + y1, z + x1, name));
        } else {
            add(new Box(x + x0, y + y0, z + z0, x + x1, y + y1, z + z1, name));
        }
    }

    /** the block's name, as the server reads it. */
    public static String toggleName(String state) {
        return state.startsWith("IRON_") ? "IRON_DOOR" : state.startsWith("DOOR_") ? "OAK_DOOR"
                : state.startsWith("TD_") ? "OAK_TRAPDOOR" : "OAK_FENCE_GATE";
    }

    /**
     * puts the state into the cell. The door is closed on the -z face of the cell (3/16 thick) and opens
     * onto the -x face, the gate is a bar 1.5 tall across the middle of z, the trapdoor opens onto the +z face.
     */
    public World toggleBlock(int x, int y, int z, String state) {
        remove(x, y, z);
        specials.remove(cell(x, y, z));
        toggles.put(cell(x, y, z), state);
        String name = toggleName(state);
        double t = 0.1875;
        boolean open = isOpen(state);
        boolean turned = state.endsWith("_X");
        if (state.startsWith("IRON_") || state.startsWith("DOOR_")) {
            if (open) {
                addTurned(x, y, z, turned, 0, 0, 0, t, 1, 1, name);
            } else {
                addTurned(x, y, z, turned, 0, 0, 0, 1, 1, t, name);
            }
        } else if (state.startsWith("TD_")) {
            add(open ? new Box(x, y, z + 1 - t, x + 1, y + 1, z + 1, name)
                    : state.equals("TD_TOP") ? new Box(x, y + 1 - t, z, x + 1, y + 1, z + 1, name)
                    : new Box(x, y, z, x + 1, y + t, z + 1, name));
        } else if (!open) {
            addTurned(x, y, z, turned, 0.375, 0, 0, 0.625, 1.5, 1, name);
        }
        return this;
    }

    /**
     * a two-high door with its lower half at y: closed, a plate on the -z face of the cell (open, on the -x
     * face); {@code turned}: closed on the -x face, open on the -z face.
     */
    public World door(int x, int y, int z, boolean open, boolean iron, boolean turned) {
        String s = (iron ? "IRON_" : "") + "DOOR_" + (open ? "OPEN_" : "CLOSED_");
        String t = turned ? "_X" : "";
        toggleBlock(x, y, z, s + "LOWER" + t);
        return toggleBlock(x, y + 1, z, s + "UPPER" + t);
    }

    /**
     * a click on the cell, as useWithoutItem: a wooden door (both halves), a wooden trapdoor or a gate
     * changes state. Returns the changed cells {x, y, z}; none for an iron door or a cell that does not toggle.
     */
    public List<int[]> toggle(int x, int y, int z) {
        String state = toggleAt(x, y, z);
        if (state == null || state.startsWith("IRON_")) {
            return new ArrayList<>();
        }
        return flip(x, y, z);
    }

    /** changes the cell's state (and a door's other half) whatever it is: an iron door too (a bench cheat). */
    public List<int[]> flip(int x, int y, int z) {
        List<int[]> out = new ArrayList<>();
        String state = toggleAt(x, y, z);
        if (state == null) {
            return out;
        }
        toggleBlock(x, y, z, toggled(state));
        out.add(new int[]{x, y, z});
        if (state.startsWith("DOOR_") || state.startsWith("IRON_")) {
            int oy = state.contains("LOWER") ? y + 1 : y - 1;
            String other = toggleAt(x, oy, z);
            if (other != null) {
                toggleBlock(x, oy, z, toggled(other));
                out.add(new int[]{x, oy, z});
            }
        }
        return out;
    }

    /** removes one box (an entity's, which moves: see PhysicsBench.underBoat). */
    public void removeBox(Box b) {
        boxes.remove(b);
        for (int x = (int) Math.floor(b.minX); x < Math.ceil(b.maxX); x++) {
            for (int y = (int) Math.floor(b.minY); y < Math.ceil(b.maxY); y++) {
                for (int z = (int) Math.floor(b.minZ); z < Math.ceil(b.maxZ); z++) {
                    List<Box> list = grid.get(cell(x, y, z));
                    if (list != null) {
                        list.remove(b);
                    }
                }
            }
        }
    }

    // ---- 0.12.1 (physics phase 2): special blocks ----

    /** Ladder attached to the wall on the {@code face} side ('N' = wall to the south...), 3/16 thick as in the game. */
    public World ladder(int x, int y, int z, char face) {
        double t = 3.0 / 16.0;
        switch (face) {
            case 'N':
                add(new Box(x, y, z + 1 - t, x + 1, y + 1, z + 1, "LADDER"));
                break;
            case 'S':
                add(new Box(x, y, z, x + 1, y + 1, z + t, "LADDER"));
                break;
            case 'W':
                add(new Box(x + 1 - t, y, z, x + 1, y + 1, z + 1, "LADDER"));
                break;
            default:
                add(new Box(x, y, z, x + t, y + 1, z + 1, "LADDER"));
                break;
        }
        return this;
    }

    /** Honey: box inset by 1/16 on the sides, 15/16 tall. */
    public World honey(int x, int y, int z) {
        add(new Box(x + 0.0625, y, z + 0.0625, x + 0.9375, y + 0.9375, z + 0.9375, "HONEY_BLOCK"));
        return this;
    }

    /** Soul sand: 14/16 tall. */
    public World soulSand(int x, int y, int z) {
        add(new Box(x, y, z, x + 1, y + 0.875, z + 1, "SOUL_SAND"));
        return this;
    }

    /** Bed: 9/16 tall. */
    public World bed(int x, int y, int z) {
        add(new Box(x, y, z, x + 1, y + 0.5625, z + 1, "RED_BED"));
        return this;
    }

    /** Special cells without collision: vines (VINE), bushes (SWEET_BERRY_BUSH), snow (POWDER_SNOW). */
    private final java.util.Map<Long, String> specials = new java.util.HashMap<>();

    public World special(int x0, int x1, int y0, int y1, int z0, int z1, String name) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    specials.put(cell(x, y, z), name);
                }
            }
        }
        return this;
    }

    /**
     * 0.12.1: the cell becomes another block (a server change, e.g. a powder snow trap): "AIR", "STONE" or a
     * special cell ("POWDER_SNOW"...). "WATER" a water source, "WATER_3" water with level 3 (a bucket
     * poured, the water spreading). "BUBBLE_UP" and "BUBBLE_DOWN" a bubble column (soul sand or magma
     * placed under the water); any other block takes the column away.
     */
    public void set(int x, int y, int z, String name) {
        if (name.startsWith("DOOR_") || name.startsWith("IRON_DOOR_") || name.startsWith("TD_")
                || name.startsWith("GATE_")) {
            bubbles.remove(cell(x, y, z));
            toggleBlock(x, y, z, name);
            return;
        }
        if (name.equals("BUBBLE_UP") || name.equals("BUBBLE_DOWN")) {
            remove(x, y, z);
            specials.remove(cell(x, y, z));
            bubbles(x, x, y, y, z, z, name.equals("BUBBLE_DOWN"));
            return;
        }
        bubbles.remove(cell(x, y, z));
        if (name.equals("WATER") || name.startsWith("WATER_")) {
            water(x, x, y, y, z, z);
            levels.remove(cell(x, y, z));
            if (name.startsWith("WATER_")) {
                levels.put(cell(x, y, z), Integer.parseInt(name.substring(6)));
            }
            return;
        }
        remove(x, y, z);
        specials.remove(cell(x, y, z));
        if (name.equals("STONE")) {
            block(x, y, z, name);
        } else if (name.equals("TRAPDOOR_BOTTOM") || name.equals("TRAPDOOR_TOP")) {
            trapdoor(x, y, z, name.equals("TRAPDOOR_TOP"));
        } else if (name.equals("TRAPDOOR_OPEN")) {
            trapdoorOpen(x, y, z);
        } else if (!name.equals("AIR")) {
            special(x, x, y, y, z, z, name);
        }
    }

    public String specialAt(int x, int y, int z) {
        return specials.get(cell(x, y, z));
    }

    /** The name of the cell's block: the first box inside, or the special cell, or the liquids, or "AIR". */
    public String cellName(int x, int y, int z) {
        List<Box> in = inCell(x, y, z);
        if (!in.isEmpty()) {
            return in.get(0).name;
        }
        String special = specialAt(x, y, z);
        if (special != null) {
            return special;
        }
        // a bubble column is water to the fluid code, but its block is BUBBLE_COLUMN
        return isWeb(x, y, z) ? "COBWEB" : isWater(x, y, z) ? bubbleAt(x, y, z) != null ? "BUBBLE_COLUMN" : "WATER"
                : isLava(x, y, z) ? "LAVA" : "AIR";
    }

    // ---- 0.12.1 (physics phase 2): lava (still sources, like water) ----
    private final java.util.Set<Long> lava = new java.util.HashSet<>();

    /**
     * the one who moves in this world is a strider (canStandOnFluid(lava)): to it a lava source with no
     * lava above is a half block high floor when its feet are above the middle (LiquidBlock.getCollisionShape),
     * in {@link #intersecting(double, double, double, double, double, double, double, boolean)}.
     */
    public boolean striderLava;

    /**
     * a dimension with fast lava (the Nether: FAST_LAVA, ultraWarm in 1.21.1): the lava current pushes
     * 0.007 instead of 0.0023333.
     */
    public boolean fastLava;

    /**
     * the server cannot tell how fast the lava is (a Nether or a custom dimension that is not ultra warm):
     * the platform answers -1 and the exact engine leaves the lava currents out of the model. The client still pushes
     * with {@link #fastLava}.
     */
    public boolean fastLavaUnknown;

    public World lava(int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    lava.add(cell(x, y, z));
                }
            }
        }
        return this;
    }

    public boolean isLava(int x, int y, int z) {
        return lava.contains(cell(x, y, z));
    }

    // ---- 0.12.1: cobwebs (not solid: separate cells) ----
    private final java.util.Set<Long> webs = new java.util.HashSet<>();

    public World web(int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    webs.add(cell(x, y, z));
                }
            }
        }
        return this;
    }

    public boolean isWeb(int x, int y, int z) {
        return webs.contains(cell(x, y, z));
    }

    /** Does the bounding box touch a cobweb? */
    public boolean anyWeb(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
            for (int y = (int) Math.floor(minY); y <= (int) Math.floor(maxY); y++) {
                for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                    if (isWeb(x, y, z)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ---- 0.12.1: water (not solid: separate cells, still sources) ----
    private final java.util.Set<Long> water = new java.util.HashSet<>();

    public World water(int x0, int x1, int y0, int y1, int z0, int z1) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    water.add(cell(x, y, z));
                }
            }
        }
        return this;
    }

    public boolean isWater(int x, int y, int z) {
        return water.contains(cell(x, y, z));
    }

    // the weather of a Riptide launch (level.isRaining with the rain level settled; sky and biome ignored)
    public boolean raining;

    /**
     * the highest MOTION_BLOCKING block of the column (x, z) (a box touching the cell, or a liquid), the
     * y of the block; -65 when the column is empty (y 160 down to -64 scanned).
     */
    public int topMotionBlocking(int x, int z) {
        for (int y = 160; y >= -64; y--) {
            List<Box> list = grid.get(cell(x, y, z));
            if (list != null && !list.isEmpty() || isWater(x, y, z) || isLava(x, y, z)) {
                return y;
            }
        }
        return -65;
    }

    // ---- bubble columns (water sources that push: true down, over magma; false up, over soul sand) ----
    private final java.util.Map<Long, Boolean> bubbles = new java.util.HashMap<>();

    /**
     * the server cannot read the direction of the columns (BubbleColumn data missing): the block source
     * answers -1 and the exact engine leaves the columns out of the model. The client still pushes.
     */
    public boolean bubbleUnknown;

    /** the cells of the box become a bubble column, water sources that pull down or push up. */
    public World bubbles(int x0, int x1, int y0, int y1, int z0, int z1, boolean down) {
        water(x0, x1, y0, y1, z0, z1);
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    levels.remove(cell(x, y, z));
                    bubbles.put(cell(x, y, z), down);
                }
            }
        }
        return this;
    }

    /** the direction of the cell's bubble column (true: down), or null without one. */
    public Boolean bubbleAt(int x, int y, int z) {
        return bubbles.get(cell(x, y, z));
    }

    /**
     * Water height in the cell: 1 with water above, 8/9 at the surface (also under an ice block), less if flowing.
     * 8/9 also for a falling cell (level 8 or more).
     */
    double waterHeight(int x, int y, int z) {
        int level = fluidLevel(x, y, z);
        return isWater(x, y + 1, z) ? 1.0 : level == 0 || level >= 8 ? 8.0 / 9.0 : (8 - level) / 9.0;
    }

    // ---- flowing liquid (a level 1-7 on a water or lava cell; 0 = still source) ----
    private final java.util.Map<Long, Integer> levels = new java.util.HashMap<>();

    /**
     * the cells of the box become flowing liquid with this level (1 to 7, the amount is 8 - level): the
     * cells must already be water or lava. A row of cells with growing levels is a current toward the higher level.
     * 8 or more is a falling liquid (FALLING, amount 8), as a waterfall.
     */
    public World level(int x0, int x1, int y0, int y1, int z0, int z1, int level) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    levels.put(cell(x, y, z), level);
                }
            }
        }
        return this;
    }

    /** the level of the liquid in the cell (0 = source or no liquid). */
    public int fluidLevel(int x, int y, int z) {
        return levels.getOrDefault(cell(x, y, z), 0);
    }

    /** FluidState.getOwnHeight: amount / 9 (8/9 for a source), 0 without liquid. */
    public float ownHeight(int x, int y, int z) {
        if (!isWater(x, y, z) && !isLava(x, y, z)) {
            return 0.0F;
        }
        int level = fluidLevel(x, y, z);
        return (float) (level >= 8 ? 8 : 8 - level) / 9.0F; // a falling liquid has amount 8
    }

    /** a falling liquid (level 8 or more: FlowingFluid.FALLING). */
    public boolean isFalling(int x, int y, int z) {
        return (isWater(x, y, z) || isLava(x, y, z)) && fluidLevel(x, y, z) >= 8;
    }

    /**
     * the "blocks" test of FlowingFluid.getFlow for a neighbor without liquid (blocksMotion up to 26.2, the
     * tag blocks_fluid_flow in 26.3). Every box in the cell blocks here (the bench puts no thin block next to a
     * current), and so do the cells without collision that are force-solid or in the tag: signs, banners, pressure
     * plates, dead coral, sculk vein.
     */
    public boolean blocksFlow(int x, int y, int z) {
        if (!inCell(x, y, z).isEmpty()) {
            return true;
        }
        String s = specialAt(x, y, z);
        return s != null && (s.endsWith("_SIGN") || s.endsWith("_BANNER") || s.endsWith("_PRESSURE_PLATE")
                || s.startsWith("DEAD_") && s.contains("CORAL") || s.equals("SCULK_VEIN"));
    }

    /**
     * FlowingFluid.isSolidFace for a horizontal side: false with the same liquid and for ice, true for a
     * full block (its sides are sturdy); the bench has no other block next to a waterfall.
     */
    public boolean solidFace(int x, int y, int z, boolean water) {
        if (water ? isWater(x, y, z) : isLava(x, y, z)) {
            return false;
        }
        for (Box b : inCell(x, y, z)) {
            if (b.minX == x && b.minY == y && b.minZ == z && b.maxX == x + 1 && b.maxY == y + 1 && b.maxZ == z + 1
                    && !b.name.equals("ICE") && !b.name.equals("FROSTED_ICE")) {
                return true;
            }
        }
        return false;
    }

    /** How deep the water is above the bounding box's footprint (0 if outside): getFluidHeight(WATER). */
    public double waterDepth(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        double depth = 0.0;
        for (int x = (int) Math.floor(minX + 0.001); x < Math.ceil(maxX - 0.001); x++) {
            for (int y = (int) Math.floor(minY + 0.001); y < Math.ceil(maxY - 0.001); y++) {
                for (int z = (int) Math.floor(minZ + 0.001); z < Math.ceil(maxZ - 0.001); z++) {
                    if (isWater(x, y, z)) {
                        depth = Math.max(depth, y + waterHeight(x, y, z) - (minY + 0.001));
                    }
                }
            }
        }
        return depth;
    }

    /** containsAnyLiquid: any water cell inside the bounding box. */
    public boolean anyWater(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (int x = (int) Math.floor(minX); x < Math.ceil(maxX); x++) {
            for (int y = (int) Math.floor(minY); y < Math.ceil(maxY); y++) {
                for (int z = (int) Math.floor(minZ); z < Math.ceil(maxZ); z++) {
                    if (isWater(x, y, z)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Like updateFluidHeightAndDoFluidPushing: the bounding box (shrunk by 0.001) touches water below its surface. */
    public boolean inWater(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        minX += 0.001;
        minY += 0.001;
        minZ += 0.001;
        maxX -= 0.001;
        maxY -= 0.001;
        maxZ -= 0.001;
        for (int x = (int) Math.floor(minX); x < Math.ceil(maxX); x++) {
            for (int y = (int) Math.floor(minY); y < Math.ceil(maxY); y++) {
                for (int z = (int) Math.floor(minZ); z < Math.ceil(maxZ); z++) {
                    if (isWater(x, y, z) && y + waterHeight(x, y, z) >= minY) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Collision of a box moving along an axis (0=x,1=y,2=z): shortened movement. */
    public double clip(double[] aabb, int axis, double move) {
        if (move == 0.0) {
            return 0.0;
        }
        double ext = Math.abs(move) + 1.0;
        for (Box b : near(aabb[0] - ext, aabb[1] - ext, aabb[2] - ext, aabb[3] + ext, aabb[4] + ext, aabb[5] + ext)) {
            // overlap on the other two axes
            boolean ox = aabb[0] < b.maxX && aabb[3] > b.minX;
            boolean oy = aabb[1] < b.maxY && aabb[4] > b.minY;
            boolean oz = aabb[2] < b.maxZ && aabb[5] > b.minZ;
            if (axis == 0 && oy && oz) {
                if (move > 0 && aabb[3] <= b.minX + 1e-9) {
                    move = Math.min(move, b.minX - aabb[3]);
                } else if (move < 0 && aabb[0] >= b.maxX - 1e-9) {
                    move = Math.max(move, b.maxX - aabb[0]);
                }
            } else if (axis == 1 && ox && oz) {
                if (move > 0 && aabb[4] <= b.minY + 1e-9) {
                    move = Math.min(move, b.minY - aabb[4]);
                } else if (move < 0 && aabb[1] >= b.maxY - 1e-9) {
                    move = Math.max(move, b.maxY - aabb[1]);
                }
            } else if (axis == 2 && ox && oy) {
                if (move > 0 && aabb[5] <= b.minZ + 1e-9) {
                    move = Math.min(move, b.minZ - aabb[5]);
                } else if (move < 0 && aabb[2] >= b.maxZ - 1e-9) {
                    move = Math.max(move, b.maxZ - aabb[2]);
                }
            }
        }
        return move;
    }

    // ---- scaffolding, a shape that depends on who touches it ----

    /** For each scaffolding cell: whether it hangs in the air (BOTTOM with a distance above 0). */
    private final java.util.Map<Long, Boolean> scaffolds = new java.util.HashMap<>();

    /** ScaffoldingBlock.STABLE_SHAPE: the top slab and the four legs, relative to the block's corner. */
    public static final double[] SCAFFOLD_STABLE = {
            0.0, 0.875, 0.0, 1.0, 1.0, 1.0,
            0.0, 0.0, 0.0, 0.125, 1.0, 0.125,
            0.875, 0.0, 0.0, 1.0, 1.0, 0.125,
            0.0, 0.0, 0.875, 0.125, 1.0, 1.0,
            0.875, 0.0, 0.875, 1.0, 1.0, 1.0};
    /** ScaffoldingBlock.UNSTABLE_SHAPE_BOTTOM: the bottom slab of a hanging scaffolding. */
    public static final double[] SCAFFOLD_BOTTOM = {0.0, 0.0, 0.0, 1.0, 0.125, 1.0};
    private static final double[] NO_SHAPE = new double[0];

    /**
     * Scaffolding: among the boxes with its full shape, which is what the server sees (CollisionContext.empty: the
     * sampler, the walls, the ceilings and the snapshot), and marked so that the client's queries
     * ({@link #intersecting(double, double, double, double, double, double, double, boolean)}) take the shape from
     * who touches it. {@code hanging}: BOTTOM with a distance above 0 (nothing below holds it).
     */
    public World scaffold(int x, int y, int z, boolean hanging) {
        for (int i = 0; i < SCAFFOLD_STABLE.length; i += 6) {
            add(new Box(x + SCAFFOLD_STABLE[i], y + SCAFFOLD_STABLE[i + 1], z + SCAFFOLD_STABLE[i + 2],
                    x + SCAFFOLD_STABLE[i + 3], y + SCAFFOLD_STABLE[i + 4], z + SCAFFOLD_STABLE[i + 5], "SCAFFOLDING"));
        }
        scaffolds.put(cell(x, y, z), hanging);
        return this;
    }

    /** null if the cell holds no scaffolding, otherwise whether it hangs in the air. */
    public Boolean scaffoldAt(int x, int y, int z) {
        return scaffolds.get(cell(x, y, z));
    }

    /**
     * ScaffoldingBlock.getCollisionShape for an entity with its feet at {@code bottom} (EntityCollisionContext:
     * isAbove compares the feet with the shape's top minus 1e-5F), holding shift or not (isDescending).
     */
    public static double[] scaffoldShape(boolean hanging, int by, double bottom, boolean descending) {
        if (bottom > by + 1.0 - (double) 1.0E-5F && !descending) {
            return SCAFFOLD_STABLE;
        }
        if (hanging && bottom > by + 0.0 - (double) 1.0E-5F) {
            return SCAFFOLD_BOTTOM;
        }
        return NO_SHAPE;
    }

    /**
     * the boxes that (strictly) intersect the region for an entity with its feet at {@code bottom},
     * holding shift or not: scaffolding with the shape from who touches it, the rest as in the list.
     */
    public List<Box> intersecting(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                  double bottom, boolean descending) {
        List<Box> out = new ArrayList<>();
        for (Box b : near(minX, minY, minZ, maxX, maxY, maxZ)) {
            if (!b.name.equals("SCAFFOLDING") && b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                out.add(b);
            }
        }
        if (striderLava) {
            // LiquidBlock.STABLE_SHAPE (half a block) for a strider above it, on a source (LEVEL 0) whose
            // block above holds no lava
            for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
                for (int y = (int) Math.floor(minY); y <= (int) Math.floor(maxY); y++) {
                    for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                        if (!isLava(x, y, z) || fluidLevel(x, y, z) != 0 || isLava(x, y + 1, z)
                                || !(bottom > (double) y + 0.5 - (double) 1.0E-5F)) {
                            continue;
                        }
                        Box b = new Box(x, y, z, x + 1, y + 0.5, z + 1, "LAVA");
                        if (b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                            out.add(b);
                        }
                    }
                }
            }
        }
        if (scaffolds.isEmpty()) {
            return out;
        }
        for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
            for (int y = (int) Math.floor(minY) - 1; y <= (int) Math.floor(maxY); y++) {
                for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                    Boolean hanging = scaffolds.get(cell(x, y, z));
                    if (hanging == null) {
                        continue;
                    }
                    double[] s = scaffoldShape(hanging, y, bottom, descending);
                    for (int i = 0; i < s.length; i += 6) {
                        Box b = new Box(x + s[i], y + s[i + 1], z + s[i + 2], x + s[i + 3], y + s[i + 4], z + s[i + 5],
                                "SCAFFOLDING");
                        if (b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                            out.add(b);
                        }
                    }
                }
            }
        }
        return out;
    }

    /** like {@link #collides}, for an entity with its feet at {@code bottom} (see above). */
    public boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                            double bottom, boolean descending) {
        return !intersecting(minX, minY, minZ, maxX, maxY, maxZ, bottom, descending).isEmpty();
    }

    /**
     * WorldSampler.support: the blocks without the scaffolding, which is a support apart ("soft": see
     * {@link #scaffoldTopIn}).
     */
    public boolean collidesBlocks(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (Box b : near(minX, minY, minZ, maxX, maxY, maxZ)) {
            if (!b.name.equals("SCAFFOLDING") && b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                return true;
            }
        }
        return false;
    }

    /** WorldSampler.support: a scaffolding under the footprint with its top between minY and maxY. */
    public boolean scaffoldTopIn(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
            for (int y = (int) Math.floor(minY) - 1; y <= (int) Math.floor(maxY); y++) {
                for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                    if (scaffolds.containsKey(cell(x, y, z)) && y + 1.0 >= minY && y + 1.0 <= maxY) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 0.12.1: the boxes that (strictly) intersect the region. */
    public List<Box> intersecting(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        List<Box> out = new ArrayList<>();
        for (Box b : near(minX, minY, minZ, maxX, maxY, maxZ)) {
            if (b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                out.add(b);
            }
        }
        return out;
    }

    /** 0.12.1: the boxes that sit in the cell (x, y, z) (their low corner is there). */
    public List<Box> inCell(int x, int y, int z) {
        List<Box> out = new ArrayList<>();
        List<Box> list = grid.get(cell(x, y, z));
        if (list != null) {
            for (Box b : list) {
                if ((int) Math.floor(b.minX) == x && (int) Math.floor(b.minY) == y && (int) Math.floor(b.minZ) == z) {
                    out.add(b);
                }
            }
        }
        return out;
    }

    public boolean collides(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        for (Box b : near(minX, minY, minZ, maxX, maxY, maxZ)) {
            if (b.intersects(minX, minY, minZ, maxX, maxY, maxZ)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 0.12.1: the supporting block (mainSupportingBlockPos): among the blocks touching the footprint, the one whose
     * center is closest to the player. Vanilla reads friction there, not under the center: on the edge of a water
     * hole the ice counts. Null if there is none.
     */
    public String supportingName(double px, double py, double pz, double half) {
        Box best = null;
        double bestDist = Double.MAX_VALUE;
        for (Box b : near(px - half, py - 1.0e-6, pz - half, px + half, py, pz + half)) {
            if (b.intersects(px - half, py - 1.0e-6, pz - half, px + half, py, pz + half)) {
                double cx = (b.minX + b.maxX) / 2.0 - px;
                double cz = (b.minZ + b.maxZ) / 2.0 - pz;
                double d = cx * cx + cz * cz;
                if (d < bestDist) {
                    bestDist = d;
                    best = b;
                }
            }
        }
        if (best == null) {
            return null;
        }
        // getOnPos(0.500001): the column of the supporting block, half a block below the feet (under a slab: the block below)
        return nameAt(Math.floor(best.minX) + 0.5, py - 0.500001, Math.floor(best.minZ) + 0.5);
    }

    /** Name of the block containing the point (or "AIR"). */
    public String nameAt(double x, double y, double z) {
        List<Box> local = near(x, y, z, x, y, z);
        for (Box b : local) {
            if (x >= b.minX && x < b.maxX && y >= b.minY && y < b.maxY && z >= b.minZ && z < b.maxZ) {
                return b.name;
            }
        }
        // full cell: for friction the cell is enough
        int bx = (int) Math.floor(x);
        int by = (int) Math.floor(y);
        int bz = (int) Math.floor(z);
        for (Box b : local) {
            if (b.minX <= bx && b.maxX >= bx + 1 && b.minZ <= bz && b.maxZ >= bz + 1
                    && Math.floor(b.minY) == by) {
                return b.name;
            }
        }
        if (isWater(bx, by, bz)) {
            return bubbleAt(bx, by, bz) != null ? "BUBBLE_COLUMN" : "WATER";
        }
        if (isLava(bx, by, bz)) {
            return "LAVA";
        }
        String special = specialAt(bx, by, bz);
        return special != null ? special : isWeb(bx, by, bz) ? "COBWEB" : "AIR";
    }
}
