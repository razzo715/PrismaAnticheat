package sim;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Simulates a Spigot server for the plugin's classes: the plugin loader
 * rejects every Paper class (io.papermc, com.destroystokyo), as happens
 * on Spigot. Loads, verifies and initializes all classes, reads the listener
 * methods the way Bukkit does, and tries the Compat fallbacks.
 */
public final class SpigotSim {

    static class PluginLoader extends URLClassLoader {
        PluginLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("io.papermc.") || name.startsWith("com.destroystokyo.")) {
                throw new ClassNotFoundException("Spigot: " + name);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null && name.startsWith("dev.prisma.")) {
                    c = findClass(name);
                }
                if (c == null) {
                    c = getParent().loadClass(name);
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path classes = Path.of(args[0]);
        PluginLoader loader = new PluginLoader(new URL[]{classes.toUri().toURL()}, SpigotSim.class.getClassLoader());
        List<String> names = new ArrayList<>();
        try (Stream<Path> s = Files.walk(classes)) {
            s.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                String rel = classes.relativize(p).toString();
                names.add(rel.substring(0, rel.length() - 6).replace(File.separatorChar, '.'));
            });
        }
        int errors = 0;
        int ok = 0;
        Class<?> listener = Class.forName("org.bukkit.event.Listener");
        for (String n : names) {
            if (n.equals("dev.prisma.ac.listener.PaperElytraListener")
                    || n.equals("dev.prisma.ac.esp.PaperTrackListener")) {
                continue; // registered only on Paper
            }
            try {
                Class<?> c = Class.forName(n, true, loader);
                // like Bukkit.registerEvents / PluginManager: reads all the methods
                c.getDeclaredMethods();
                c.getDeclaredFields();
                c.getDeclaredConstructors();
                if (listener.isAssignableFrom(c)) {
                    c.getMethods();
                }
                ok++;
            } catch (Throwable t) {
                errors++;
                System.out.println("ERROR " + n + " -> " + t);
            }
        }
        System.out.println("classes loaded and verified: " + ok + ", errors: " + errors);

        Class<?> compat = Class.forName("dev.prisma.ac.compat.Compat", true, loader);
        boolean paperEvent = (boolean) compat.getField("PAPER_ELYTRA_EVENT").get(null);
        System.out.println("PAPER_ELYTRA_EVENT on simulated Spigot = " + paperEvent + (paperEvent ? "  ERROR" : "  OK"));
        System.out.println("platform = " + compat.getMethod("platform").invoke(null));
        if (paperEvent) {
            errors++;
        }
        boolean trackEvent = (boolean) compat.getField("PAPER_TRACK_EVENT").get(null);
        System.out.println("PAPER_TRACK_EVENT on simulated Spigot = " + trackEvent + (trackEvent ? "  ERROR" : "  OK"));
        if (trackEvent) {
            errors++;
        }

        // ---- collisions without hasCollisionsIn ----
        Object world = fakeWorld(loader);
        Class<?> bbClass = Class.forName("org.bukkit.util.BoundingBox");
        Class<?> worldClass = Class.forName("org.bukkit.World");
        Method has = compat.getMethod("hasCollisions", worldClass, bbClass);
        Object[][] cases = {
                // box, expected
                {bb(bbClass, 0.2, 63.95, 0.2, 0.8, 64.001, 0.8), true, "feet on top of a full block"},
                {bb(bbClass, 0.2, 64.05, 0.2, 0.8, 65.0, 0.8), false, "5 cm above a full block"},
                {bb(bbClass, 1.2, 63.45, 0.2, 1.8, 63.501, 0.8), true, "feet on top of a bottom slab"},
                {bb(bbClass, 1.2, 63.55, 0.2, 1.8, 64.0, 0.8), false, "above the slab, detached"},
                {bb(bbClass, 2.3, 64.45, 0.3, 2.7, 64.501, 0.7), true, "feet on top of a fence (1.5 high)"},
                {bb(bbClass, 2.0, 64.0, 0.0, 2.3, 64.4, 0.3), false, "next to the fence post"},
                {bb(bbClass, 5.2, 63.95, 0.2, 5.8, 64.001, 0.8), true, "on top of a boat (entity)"},
                {bb(bbClass, 8.2, 63.95, 0.2, 8.8, 64.001, 0.8), false, "empty"},
        };
        for (Object[] k : cases) {
            boolean got = (boolean) has.invoke(null, world, k[0]);
            boolean okc = got == (boolean) k[1];
            if (!okc) {
                errors++;
            }
            System.out.printf("%-6s %-40s %s%n", okc ? "OK" : "ERROR", k[2], got);
        }
        // ---- 0.12.1: server without PacketEvents ----
        // PrismaPlugin must load and verify anyway (to unload itself and ask for a restart). The loader
        // hides every PacketEvents class; PacketEventsHook instead must NOT load (proves that it hides them).
        PluginLoader noPe = new PluginLoader(new URL[]{classes.toUri().toURL()}, SpigotSim.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.github.retrooper.") || name.startsWith("io.github.retrooper.")) {
                    throw new ClassNotFoundException("without PacketEvents: " + name);
                }
                return super.loadClass(name, resolve);
            }
        };
        String[][] withoutPe = {
                {"dev.prisma.ac.PrismaPlugin", "si carica"},
                {"dev.prisma.ac.compat.PacketEventsInstaller", "si carica"},
                {"dev.prisma.ac.compat.PacketEventsHook", "non si carica"}};
        for (String[] k : withoutPe) {
            boolean loaded;
            String why = "";
            try {
                Class<?> c = Class.forName(k[0], true, noPe);
                c.getDeclaredMethods();
                loaded = true;
            } catch (Throwable t) {
                loaded = false;
                why = " (" + t + ")";
            }
            boolean right = loaded == k[1].equals("si carica");
            if (!right) {
                errors++;
            }
            System.out.printf("%-6s without PacketEvents %-45s %s%s%n", right ? "OK" : "ERROR", k[0], k[1],
                    right ? "" : why);
        }
        System.out.println(errors == 0 ? "SIMULATED SPIGOT: ALL OK" : "SIMULATED SPIGOT: " + errors + " ERRORS");
        if (errors > 0) {
            System.exit(1);
        }
    }

    static Object bb(Class<?> c, double a, double b, double cc, double d, double e, double f) throws Exception {
        return c.getConstructor(double.class, double.class, double.class, double.class, double.class, double.class)
                .newInstance(a, b, cc, d, e, f);
    }

    /** A fake world: full block at (0,63,0), slab at (1,63,0), fence at (2,63,0), boat at x=5. */
    static Object fakeWorld(ClassLoader loader) throws Exception {
        Class<?> worldClass = Class.forName("org.bukkit.World");
        Class<?> blockClass = Class.forName("org.bukkit.block.Block");
        Class<?> shapeClass = Class.forName("org.bukkit.util.VoxelShape");
        Class<?> bbClass = Class.forName("org.bukkit.util.BoundingBox");
        Class<?> material = Class.forName("org.bukkit.Material");
        Object air = Enum.valueOf((Class) material, "AIR");
        Object stone = Enum.valueOf((Class) material, "STONE");
        return Proxy.newProxyInstance(SpigotSim.class.getClassLoader(), new Class<?>[]{worldClass}, (proxy, m, a) -> {
            switch (m.getName()) {
                case "hasCollisionsIn":
                    throw new NoSuchMethodError("org.bukkit.World.hasCollisionsIn (Spigot)");
                case "getBlockAt": {
                    int x = (int) a[0];
                    int y = (int) a[1];
                    int z = (int) a[2];
                    List<Object> boxes = new ArrayList<>();
                    if (y == 63 && z == 0 && x == 0) {
                        boxes.add(bb(bbClass, 0, 0, 0, 1, 1, 1));
                    } else if (y == 63 && z == 0 && x == 1) {
                        boxes.add(bb(bbClass, 0, 0, 0, 1, 0.5, 1));
                    } else if (y == 63 && z == 0 && x == 2) {
                        boxes.add(bb(bbClass, 0.375, 0, 0.375, 0.625, 1.5, 0.625));
                    }
                    Object type = boxes.isEmpty() ? air : stone;
                    Object shape = Proxy.newProxyInstance(SpigotSim.class.getClassLoader(), new Class<?>[]{shapeClass}, (p2, m2, a2) -> {
                        if (m2.getName().equals("getBoundingBoxes")) {
                            return boxes;
                        }
                        throw new UnsupportedOperationException(m2.getName());
                    });
                    return Proxy.newProxyInstance(SpigotSim.class.getClassLoader(), new Class<?>[]{blockClass}, (p3, m3, a3) -> {
                        switch (m3.getName()) {
                            case "getType": return type;
                            case "getCollisionShape": return shape;
                            default: throw new UnsupportedOperationException(m3.getName());
                        }
                    });
                }
                case "getNearbyEntities": {
                    Object box = a[0];
                    double minX = (double) bbClass.getMethod("getMinX").invoke(box);
                    double maxX = (double) bbClass.getMethod("getMaxX").invoke(box);
                    List<Object> out = new ArrayList<>();
                    if (minX < 5.9 && maxX > 4.9) {
                        Class<?> entityClass = Class.forName("org.bukkit.entity.Entity");
                        Class<?> typeClass = Class.forName("org.bukkit.entity.EntityType");
                        Object boat = Enum.valueOf((Class) typeClass, "OAK_BOAT");
                        Object e = Proxy.newProxyInstance(SpigotSim.class.getClassLoader(), new Class<?>[]{entityClass}, (p4, m4, a4) -> {
                            if (m4.getName().equals("getType")) {
                                return boat;
                            }
                            throw new UnsupportedOperationException(m4.getName());
                        });
                        java.util.function.Predicate<Object> filter = (java.util.function.Predicate<Object>) a[1];
                        if (filter == null || filter.test(e)) {
                            out.add(e);
                        }
                    }
                    return out;
                }
                default:
                    throw new UnsupportedOperationException(m.getName());
            }
        });
    }
}
