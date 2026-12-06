package sim;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Link check of the plugin against another server API (0.12.1, for 26.x): every class, method and field of Bukkit,
 * Paper, Adventure and PacketEvents that the compiled plugin references must exist there with the same descriptor,
 * as the JVM will look for it when that code runs. It does what compiling against the new API would do, without a
 * JDK 25: the plugin's class files are parsed, the API jars are loaded (without initializing anything) on whatever
 * JVM runs this, which must be the one the API needs (Java 25 for Paper 26.x).
 *
 * <pre>java -cp banco-classes;api-jars... sim.ApiCheck build/classes/java/main build/api26</pre>
 */
public final class ApiCheck {

    private static final String[] EXTERNAL = {"org/bukkit/", "io/papermc/", "net/kyori/", "com/github/retrooper/",
            "io/github/retrooper/", "net/md_5/", "com/destroystokyo/", "org/spigotmc/"};

    private ApiCheck() {
    }

    /** A reference to an external member: owner, name, descriptor, kind (field/method). */
    record Ref(String owner, String name, String desc, boolean field) {
    }

    public static void main(String[] args) throws Exception {
        Path classes = Paths.get(args[0]);
        List<URL> urls = new ArrayList<>();
        try (Stream<Path> jars = Files.list(Paths.get(args[1]))) {
            for (Path jar : (Iterable<Path>) jars::iterator) {
                if (jar.toString().endsWith(".jar")) {
                    urls.add(jar.toUri().toURL());
                }
            }
        }
        for (int i = 2; i < args.length; i++) {
            urls.add(Paths.get(args[i]).toUri().toURL());
        }
        ClassLoader api = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
        TreeMap<String, Set<String>> users = new TreeMap<>();
        Set<String> classRefs = new TreeSet<>();
        Set<Ref> refs = new HashSet<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                if (!f.toString().endsWith(".class")) {
                    continue;
                }
                String user = classes.relativize(f).toString().replace('\\', '/');
                try (InputStream in = Files.newInputStream(f)) {
                    scan(new DataInputStream(in), user, classRefs, refs, users);
                }
            }
        }
        int missing = 0;
        for (String c : classRefs) {
            if (load(api, c) == null) {
                System.out.println("MISSING CLASS " + c.replace('/', '.') + "   (used by " + users.get("C " + c) + ")");
                missing++;
            }
        }
        for (Ref r : refs) {
            Class<?> owner = load(api, r.owner());
            if (owner == null) {
                continue; // already reported
            }
            boolean ok = r.field() ? hasField(owner, r.name(), r.desc()) : hasMethod(owner, r.name(), r.desc());
            if (!ok) {
                System.out.println((r.field() ? "MISSING FIELD " : "MISSING METHOD ") + r.owner().replace('/', '.') + "."
                        + r.name() + r.desc() + "   (used by " + users.get((r.field() ? "F " : "M ") + r.owner() + "."
                        + r.name() + r.desc()) + ")");
                missing++;
            }
        }
        System.out.println("riferimenti esterni: " + classRefs.size() + " classi, " + refs.size() + " membri; mancanti: "
                + missing);
    }

    private static boolean external(String owner) {
        for (String p : EXTERNAL) {
            if (owner.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> load(ClassLoader api, String internal) {
        try {
            return Class.forName(internal.replace('/', '.'), false, api);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Parses the constant pool of one class file and collects the external references. */
    private static void scan(DataInputStream in, String user, Set<String> classRefs, Set<Ref> refs,
                             TreeMap<String, Set<String>> users) throws IOException {
        if (in.readInt() != 0xCAFEBABE) {
            return;
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        Object[] pool = new Object[count];
        int[][] links = new int[count][];
        int[] tags = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            tags[i] = tag;
            switch (tag) {
                case 1 -> pool[i] = in.readUTF();
                case 3, 4 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++;
                }
                case 7, 8, 16, 19, 20 -> links[i] = new int[]{in.readUnsignedShort()};
                case 9, 10, 11, 12, 17, 18 -> links[i] = new int[]{in.readUnsignedShort(), in.readUnsignedShort()};
                case 15 -> links[i] = new int[]{in.readUnsignedByte(), in.readUnsignedShort()};
                default -> throw new IOException("tag " + tag + " in " + user);
            }
        }
        for (int i = 1; i < count; i++) {
            if (tags[i] == 7) {
                String name = (String) pool[links[i][0]];
                String element = name;
                while (element.startsWith("[")) {
                    element = element.substring(1);
                }
                if (element.startsWith("L") && element.endsWith(";")) {
                    element = element.substring(1, element.length() - 1);
                }
                if (external(element)) {
                    classRefs.add(element);
                    users.computeIfAbsent("C " + element, k -> new TreeSet<>()).add(user);
                }
            } else if (tags[i] == 9 || tags[i] == 10 || tags[i] == 11) {
                String owner = (String) pool[links[links[i][0]][0]];
                if (!external(owner)) {
                    continue;
                }
                int[] nat = links[links[i][1]];
                String name = (String) pool[nat[0]];
                String desc = (String) pool[nat[1]];
                Ref r = new Ref(owner, name, desc, tags[i] == 9);
                refs.add(r);
                users.computeIfAbsent((r.field() ? "F " : "M ") + owner + "." + name + desc, k -> new TreeSet<>()).add(user);
            }
        }
    }

    private static boolean hasField(Class<?> owner, String name, String desc) {
        for (Class<?> c : hierarchy(owner)) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name) && descriptor(f.getType()).equals(desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasMethod(Class<?> owner, String name, String desc) {
        for (Class<?> c : hierarchy(owner)) {
            if (name.equals("<init>")) {
                for (Constructor<?> k : c.getDeclaredConstructors()) {
                    if (descriptor(k.getParameterTypes(), void.class).equals(desc)) {
                        return true;
                    }
                }
                return false; // constructors are not inherited
            }
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && descriptor(m.getParameterTypes(), m.getReturnType()).equals(desc)) {
                    return true;
                }
            }
        }
        // methods of Object called on an interface type
        for (Method m : Object.class.getDeclaredMethods()) {
            if (m.getName().equals(name) && descriptor(m.getParameterTypes(), m.getReturnType()).equals(desc)) {
                return true;
            }
        }
        return false;
    }

    /** The class, its superclasses and all their interfaces. */
    private static List<Class<?>> hierarchy(Class<?> start) {
        List<Class<?>> out = new ArrayList<>();
        Set<Class<?>> seen = new HashSet<>();
        Deque<Class<?>> todo = new ArrayDeque<>();
        todo.add(start);
        while (!todo.isEmpty()) {
            Class<?> c;
            try {
                c = todo.poll();
                if (c == null || !seen.add(c)) {
                    continue;
                }
                out.add(c);
                if (c.getSuperclass() != null) {
                    todo.add(c.getSuperclass());
                }
                todo.addAll(List.of(c.getInterfaces()));
            } catch (Throwable broken) {
                // a type that cannot be linked: what was found so far is enough
            }
        }
        return out;
    }

    private static String descriptor(Class<?>[] params, Class<?> ret) {
        StringBuilder b = new StringBuilder("(");
        for (Class<?> p : params) {
            b.append(descriptor(p));
        }
        return b.append(')').append(descriptor(ret)).toString();
    }

    private static String descriptor(Class<?> c) {
        if (c.isArray()) {
            return c.getName().replace('.', '/');
        }
        if (c.isPrimitive()) {
            if (c == void.class) {
                return "V";
            }
            if (c == boolean.class) {
                return "Z";
            }
            if (c == byte.class) {
                return "B";
            }
            if (c == char.class) {
                return "C";
            }
            if (c == short.class) {
                return "S";
            }
            if (c == int.class) {
                return "I";
            }
            if (c == long.class) {
                return "J";
            }
            if (c == float.class) {
                return "F";
            }
            return "D";
        }
        return "L" + c.getName().replace('.', '/') + ";";
    }
}
