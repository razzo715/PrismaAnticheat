package sim;

/**
 * Boat bench. Part A: the bench boat ({@link BoatClient}) against the numbers of the vanilla 1.21.11
 * boat, so that the laps fed to the boat engine are the real thing. The expected values are worked out here
 * from the game's constants, apart from the bench boat's own code. Part B ({@link BoatLaps}): those laps judged by
 * the boat engine. Part C ({@link BoatRides}): the same boat through the real check, with its own snapshot.
 */
public final class BoatBench {

    private static final float THRUST = 0.04F;
    private static final float SIDE = 0.005F;
    private static final float LAND = 0.6F;
    private static final float ICE = 0.98F;
    private static final float BLUE_ICE = 0.989F;
    private static final float WATER = 0.9F;
    private static final float RAD = 0.017453292F;
    /**
     * Slack for the speeds on the ground. The game takes the friction as the mean of the blocks under the hull, in
     * single precision: the mean of six or nine equal frictions is one step away from the friction itself.
     */
    private static final double MEAN = 1.0E-7;

    private static int failures;
    private static int checks;

    private BoatBench() {
    }

    public static void main(String[] args) throws java.io.IOException {
        if (args.length > 0) {
            // a real recording, kept outside the repo: its #VEHICLE rows through the check
            // a second argument "from-to" prints those rows one by one
            String[] range = args.length > 1 ? args[1].split("-") : null;
            System.exit(range == null ? BoatReplay.run(args[0])
                    : BoatReplay.run(args[0], Integer.parseInt(range[0]), Integer.parseInt(range[1])));
        }
        System.out.println("BOAT BENCH - part A: the bench boat against the numbers of the vanilla 1.21.11 boat");
        tables();
        keysOneTickLate();
        land();
        ice();
        blueIce();
        mixedGround();
        water();
        turning();
        otherKeys();
        wall();
        slidingOnWall();
        ledge();
        soulSand();
        cheats();
        BoatLaps.run();
        BoatRides.run();
        System.out.println(failures == 0 ? "BOAT BENCH: ALL OK (" + checks + " tests)"
                : "BOAT BENCH: " + failures + " TESTS FAILED of " + checks);
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---- expected values ----

    /** The speed the boat settles at: every tick v = v * friction + thrust. */
    private static double terminal(double thrust, double friction) {
        return thrust / (1.0 - friction);
    }

    /** The speed after {@code ticks} ticks of thrust from a standstill. */
    private static double after(double thrust, double friction, int ticks) {
        return thrust * (1.0 - Math.pow(friction, ticks)) / (1.0 - friction);
    }

    // ---- cases ----

    private static void tables() {
        near("sine of 90 degrees (table)", BoatClient.sin(Math.PI / 2.0), 1.0, 1.0E-6);
        near("cosine of 0 (table)", BoatClient.cos(0.0), 1.0, 1.0E-7);
        near("cosine of 180 degrees (table)", BoatClient.cos((double) (180.0F * RAD)), -1.0, 1.0E-6);
    }

    /** The keys sent on a tick steer the boat on the next one. */
    private static void keysOneTickLate() {
        BoatClient b = new BoatClient(new World().floor(-2, 2, -2, 10, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        b.tick(false, false, true, false);
        near("keys: still in the tick it presses forward", b.z, 0.5, 0.0);
        truth("keys: the paddles start the tick after", !b.paddleLeft && !b.paddleRight, "paddles already moving");
        b.tick(false, false, true, false);
        near("keys: first thrust on the tick after", b.z - 0.5, (double) THRUST, 1.0E-12);
        truth("keys: forward moves both paddles", b.paddleLeft && b.paddleRight, "paddles still");
    }

    private static void land() {
        BoatClient b = new BoatClient(new World().floor(-2, 2, -2, 40, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        double dz = forward(b, 150);
        near("ground: steady speed 0.1", dz, terminal(THRUST, LAND), MEAN);
        near("ground: stays at height 64", b.y, 64.0, 0.0);
        near("ground: goes straight (x still)", b.x, 0.5, 0.0);
        truth("ground: state ON_LAND, on the ground", b.status == BoatClient.Status.ON_LAND && b.onGround, "" + b.status);
    }

    private static void ice() {
        BoatClient b = new BoatClient(new World().floor(-2, 2, -2, 420, 63, "ICE"), 0.5, 64.0, 0.5, 0.0F);
        double dz = forward(b, 200);
        near("ice: speed after 199 thrusts (steady 2.0)", dz, after(THRUST, ICE, 199), 1.0E-3);
    }

    private static void blueIce() {
        BoatClient b = new BoatClient(new World().floor(-2, 2, -2, 800, 63, "BLUE_ICE"), 0.5, 64.0, 0.5, 0.0F);
        double dz = forward(b, 300);
        near("blue ice: speed after 299 thrusts (steady 3.636)", dz, after(THRUST, BLUE_ICE, 299), 1.0E-3);
    }

    /** Half the hull on stone and half on ice: the friction is the mean of the blocks under it. */
    private static void mixedGround() {
        World w = new World().floor(-3, -1, -2, 60, 63, "STONE").floor(0, 2, -2, 60, 63, "ICE");
        BoatClient b = new BoatClient(w, 0.0, 64.0, 0.5, 0.0F);
        double dz = forward(b, 200);
        double mean = ((double) LAND + (double) ICE) / 2.0;
        near("stone and ice: mean friction 0.79", dz, terminal(THRUST, mean), 1.0E-5);
    }

    private static void water() {
        World w = new World().floor(-3, 3, -3, 60, 61, "STONE").water(-3, 3, 62, 62, -3, 60);
        BoatClient b = new BoatClient(w, 0.5, 63.2, 0.5, 0.0F);
        boolean landed = false;
        for (int t = 0; t < 40 && !landed; t++) {
            b.tick(false, false, false, false);
            landed = b.oldStatus == BoatClient.Status.IN_AIR && b.status == BoatClient.Status.IN_WATER;
        }
        truth("water: the fall ends in water", landed, "never IN_WATER");
        near("water: in the landing tick it goes to the water surface", b.y, (double) (63.0F - 0.5625F) + 0.101, 1.0E-12);
        near("water: in the landing tick it stops vertically", b.vy, 0.0, 0.0);
        for (int t = 0; t < 300; t++) {
            b.tick(false, false, false, false);
        }
        double surface = (double) (62.0F + (float) (8.0 / 9.0));
        near("water: floats 0.365625 below the surface", b.y, surface - 0.65 * (double) 0.5625F, 1.0E-7);
        double dz = forward(b, 120);
        near("water: steady speed 0.4", dz, terminal(THRUST, WATER), 1.0E-5);
        truth("water: state IN_WATER", b.status == BoatClient.Status.IN_WATER, "" + b.status);
    }

    /** Only the left key: the boat turns left (2.5 degrees a tick on land) and creeps forward. */
    private static void turning() {
        BoatClient b = new BoatClient(new World().floor(-6, 6, -6, 6, 63, "STONE"), 0.5, 64.0, 0.5, 0.0F);
        double dx = 0.0;
        double dz = 0.0;
        float turn = 0.0F;
        for (int t = 0; t < 80; t++) {
            double x = b.x;
            double z = b.z;
            float yaw = b.yaw;
            b.tick(true, false, false, false);
            dx = b.x - x;
            dz = b.z - z;
            turn = b.yaw - yaw;
        }
        double perTick = terminal(1.0, LAND);
        near("turn: 2.5 degrees per tick to the left", turn, -perTick, 1.0E-4);
        // a thrust that turns by a fixed angle every tick: the speed settles at thrust / |1 - friction * e^(i angle)|
        double angle = Math.toRadians(perTick);
        double gain = Math.sqrt(1.0 - 2.0 * (double) LAND * Math.cos(angle) + (double) LAND * (double) LAND);
        near("turn: moves forward slowly (thrust 0.005)", Math.hypot(dx, dz), (double) SIDE / gain, 1.0E-6);
        truth("turn: only the right paddle turns", b.paddleRight && !b.paddleLeft,
                "left " + b.paddleLeft + ", right " + b.paddleRight);
    }

    private static void otherKeys() {
        World w = new World().floor(-2, 2, -20, 40, 63, "STONE");
        BoatClient both = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        double dz = 0.0;
        for (int t = 0; t < 150; t++) {
            double z = both.z;
            both.tick(false, false, true, true);
            dz = both.z - z;
        }
        near("forward and back together: steady 0.0875", dz, terminal((double) (THRUST - SIDE), LAND), MEAN);
        truth("forward and back together: paddles moving", both.paddleLeft && both.paddleRight, "paddles still");

        BoatClient back = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        for (int t = 0; t < 150; t++) {
            double z = back.z;
            back.tick(false, false, false, true);
            dz = back.z - z;
        }
        near("back: steady -0.0125", dz, -terminal(SIDE, LAND), MEAN);
        truth("back: paddles still", !back.paddleLeft && !back.paddleRight, "paddles moving");

        BoatClient leftRight = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        for (int t = 0; t < 60; t++) {
            leftRight.tick(true, true, false, false);
        }
        near("left and right together: still", leftRight.z, 0.5, 0.0);
        near("left and right together: does not turn", leftRight.yaw, 0.0, 0.0);
    }

    private static void wall() {
        World w = new World().floor(-3, 3, -3, 22, 63, "STONE");
        for (int x = -3; x <= 3; x++) {
            w.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
        }
        BoatClient b = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        forward(b, 300);
        near("wall: stops with the bow against it (z 19.3125)", b.z, 20.0 - BoatClient.HALF, 1.0E-9);
        near("wall: speed zeroed on the axis", b.vz, 0.0, 0.0);
        truth("wall: horizontal collision", b.horizontalCollision, "no collision");
    }

    /** Diagonal into a wall: the speed along the wall goes on, the other axis is zeroed. */
    private static void slidingOnWall() {
        World w = new World().floor(-3, 40, -3, 22, 63, "STONE");
        for (int x = -3; x <= 40; x++) {
            w.block(x, 64, 20, "STONE").block(x, 65, 20, "STONE");
        }
        BoatClient b = new BoatClient(w, 0.5, 64.0, 0.5, -45.0F);
        double dx = 0.0;
        for (int t = 0; t < 300; t++) {
            double x = b.x;
            b.tick(false, false, true, false);
            dx = b.x - x;
        }
        double push = (double) (BoatClient.sin((double) (45.0F * RAD)) * THRUST);
        near("slanting wall: stays against the wall", b.z, 20.0 - BoatClient.HALF, 1.0E-9);
        near("slanting wall: slides along the wall", dx, terminal(push, LAND), MEAN);
    }

    /** Off a ledge four blocks high: free fall adds 0.04 a tick with no drag, then it lands and goes on. */
    private static void ledge() {
        World w = new World().floor(-3, 3, -3, 10, 63, "STONE").floor(-3, 3, 11, 60, 59, "STONE");
        BoatClient b = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        double lastDy = 0.0;
        boolean lastFree = false;
        int fall = 0;
        double worst = 0.0;
        boolean air = false;
        for (int t = 0; t < 260; t++) {
            double y = b.y;
            b.tick(false, false, true, false);
            double dy = b.y - y;
            boolean free = !b.onGround && dy < 0.0;
            if (free && lastFree) {
                worst = Math.max(worst, Math.abs(dy - lastDy + 0.04));
                fall++;
            }
            air |= b.status == BoatClient.Status.IN_AIR;
            lastDy = dy;
            lastFree = free;
        }
        truth("drop: goes through IN_AIR", air, "never in the air");
        truth("drop: fall of several ticks", fall >= 10, fall + " ticks");
        near("drop: falling 0.04 more per tick, no braking", worst, 0.0, 1.0E-12);
        near("drop: lands at height 60", b.y, 60.0, 1.0E-9);
        truth("drop: ON_LAND again", b.status == BoatClient.Status.ON_LAND && b.onGround, "" + b.status);
    }

    /** Soul sand slows what stands on it: the speed is cut to 0.4 after every move. */
    private static void soulSand() {
        World w = new World();
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 40; z++) {
                w.soulSand(x, 63, z);
            }
        }
        BoatClient b = new BoatClient(w, 0.5, 63.875, 0.5, 0.0F);
        double dz = forward(b, 150);
        near("soul sand: steady 0.0526", dz, (double) THRUST / (1.0 - (double) LAND * (double) 0.4F), MEAN);
    }

    /** The bench cheats do what they say: the engine has to catch these later. */
    private static void cheats() {
        World w = new World().floor(-2, 2, -2, 420, 63, "STONE");
        BoatClient fast = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        fast.cheatThrust = 2.0;
        near("cheat: double thrust, steady 0.2 on the ground", forward(fast, 150), 2.0 * terminal(THRUST, LAND), MEAN);

        BoatClient slick = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        slick.cheatFriction = ICE;
        near("cheat: ice friction on stone", forward(slick, 200), after(THRUST, ICE, 199), 1.0E-9);

        BoatClient lift = new BoatClient(w, 0.5, 64.0, 0.5, 0.0F);
        lift.cheatLift = 0.05;
        forward(lift, 40);
        truth("cheat: the boat rises off the ground", lift.y > 65.0, "height " + lift.y);
    }

    // ---- helpers ----

    /** Holds forward for {@code ticks} ticks; returns the last tick's move along Z. */
    private static double forward(BoatClient b, int ticks) {
        double dz = 0.0;
        for (int t = 0; t < ticks; t++) {
            double z = b.z;
            b.tick(false, false, true, false);
            dz = b.z - z;
        }
        return dz;
    }

    private static void near(String name, double got, double want, double tolerance) {
        boolean ok = Math.abs(got - want) <= tolerance;
        report(ok, name, "got " + got + ", expected " + want);
    }

    static void truth(String name, boolean ok, String detail) {
        report(ok, name, ok ? "" : detail);
    }

    static void report(boolean ok, String name, String detail) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.printf("%-6s %-58s %s%n", ok ? "OK" : "ERROR", name, detail);
    }
}
