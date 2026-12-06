package sim;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

/**
 * 0.12.1: a fake Bukkit world made of full cubes, with a real rayTraceBlocks (cell traversal,
 * like the vanilla clip on full blocks). Used to test {@link dev.prisma.ac.check.combat.HitRaycast} without a
 * server: the collision and the outline of a full cube are the same box.
 */
final class RayWorld {

    private final Set<Long> solid = new HashSet<>();
    final org.bukkit.World world;

    RayWorld() {
        world = (org.bukkit.World) Proxy.newProxyInstance(RayWorld.class.getClassLoader(),
                new Class<?>[]{org.bukkit.World.class}, (proxy, m, a) -> {
                    switch (m.getName()) {
                        case "getBlockAt":
                            return block((int) a[0], (int) a[1], (int) a[2]);
                        case "rayTraceBlocks": {
                            org.bukkit.Location start = (org.bukkit.Location) a[0];
                            Vector dir = ((Vector) a[1]).clone().normalize();
                            double max = (double) a[2];
                            double[] hit = trace(start.getX(), start.getY(), start.getZ(),
                                    dir.getX(), dir.getY(), dir.getZ(), max);
                            if (hit == null) {
                                return null;
                            }
                            Vector at = new Vector(start.getX() + dir.getX() * hit[0],
                                    start.getY() + dir.getY() * hit[0], start.getZ() + dir.getZ() * hit[0]);
                            return new RayTraceResult(at, block((int) hit[1], (int) hit[2], (int) hit[3]),
                                    face((int) hit[4], (int) hit[5], (int) hit[6]));
                        }
                        case "equals":
                            return proxy == a[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "toString":
                            return "RayWorld";
                        default:
                            throw new UnsupportedOperationException(m.getName());
                    }
                });
    }

    private static long key(int x, int y, int z) {
        return (((long) x & 0x1FFFFF) << 42) | (((long) y & 0x1FFFFF) << 21) | ((long) z & 0x1FFFFF);
    }

    void set(int x, int y, int z) {
        solid.add(key(x, y, z));
    }

    boolean isSolid(int x, int y, int z) {
        return solid.contains(key(x, y, z));
    }

    Block block(int x, int y, int z) {
        boolean full = isSolid(x, y, z);
        return (Block) Proxy.newProxyInstance(RayWorld.class.getClassLoader(), new Class<?>[]{Block.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getX":
                            return x;
                        case "getY":
                            return y;
                        case "getZ":
                            return z;
                        case "isPassable":
                            return !full;
                        case "getType":
                            return full ? Material.DIRT : Material.AIR;
                        case "getCollisionShape":
                            // the cube in block coordinates (empty for air), as CraftBlock returns it
                            return shape(full);
                        case "getWorld":
                            return world;
                        case "equals":
                            return p == a[0];
                        case "hashCode":
                            return System.identityHashCode(p);
                        case "toString":
                            return "block " + x + "," + y + "," + z;
                        default:
                            throw new UnsupportedOperationException(m.getName());
                    }
                });
    }

    private static org.bukkit.util.VoxelShape shape(boolean full) {
        java.util.List<org.bukkit.util.BoundingBox> boxes = full
                ? java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 1, 1)) : java.util.List.of();
        return (org.bukkit.util.VoxelShape) Proxy.newProxyInstance(RayWorld.class.getClassLoader(),
                new Class<?>[]{org.bukkit.util.VoxelShape.class}, (p, m, a) -> {
                    if (m.getName().equals("getBoundingBoxes")) {
                        return boxes;
                    }
                    throw new UnsupportedOperationException(m.getName());
                });
    }

    private static BlockFace face(int mx, int my, int mz) {
        for (BlockFace f : new BlockFace[]{BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH,
                BlockFace.WEST, BlockFace.EAST}) {
            if (f.getModX() == mx && f.getModY() == my && f.getModZ() == mz) {
                return f;
            }
        }
        return BlockFace.SELF;
    }

    /**
     * The first full cube along the ray within {@code max}: {t, x, y, z, face x, y, z} (the entry face,
     * facing toward the origin), or null.
     */
    double[] trace(double ox, double oy, double oz, double dx, double dy, double dz, double max) {
        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);
        if (isSolid(x, y, z)) {
            return new double[]{0.0, x, y, z, 0, 0, 0};
        }
        int sx = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int sy = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int sz = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double inf = Double.POSITIVE_INFINITY;
        double tMaxX = sx == 0 ? inf : (sx > 0 ? x + 1 - ox : ox - x) / Math.abs(dx);
        double tMaxY = sy == 0 ? inf : (sy > 0 ? y + 1 - oy : oy - y) / Math.abs(dy);
        double tMaxZ = sz == 0 ? inf : (sz > 0 ? z + 1 - oz : oz - z) / Math.abs(dz);
        double tDX = sx == 0 ? inf : 1.0 / Math.abs(dx);
        double tDY = sy == 0 ? inf : 1.0 / Math.abs(dy);
        double tDZ = sz == 0 ? inf : 1.0 / Math.abs(dz);
        while (true) {
            double t;
            int fx = 0;
            int fy = 0;
            int fz = 0;
            if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
                t = tMaxX;
                x += sx;
                tMaxX += tDX;
                fx = -sx;
            } else if (tMaxY <= tMaxZ) {
                t = tMaxY;
                y += sy;
                tMaxY += tDY;
                fy = -sy;
            } else {
                t = tMaxZ;
                z += sz;
                tMaxZ += tDZ;
                fz = -sz;
            }
            if (t > max) {
                return null;
            }
            if (isSolid(x, y, z)) {
                return new double[]{t, x, y, z, fx, fy, fz};
            }
        }
    }
}
