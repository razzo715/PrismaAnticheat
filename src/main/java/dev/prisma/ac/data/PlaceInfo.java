package dev.prisma.ac.data;

/**
 * Snapshot of a block placement, taken on the MAIN THREAD.
 *
 * The checks do not touch Bukkit: the listener computes here everything that is needed and
 * passes numbers. That way the detection logic stays testable without a server.
 *
 * v4: besides the earlier signals it carries the geometry (feet position,
 * possible eye heights, box of the clicked block, face, clicked
 * point) for the "Grim-style" checks: hidden face, distance, cursor
 * outside the block.
 */
public final class PlaceInfo {

    private final double angle;
    private final boolean sprinting;
    private final boolean sneaking;
    private final boolean jumpedRecently;
    private final boolean movedRecently;
    private final boolean onSneakBorder;

    // ---- v4 ----
    private double feetX;
    private double feetY;
    private double feetZ;
    private double[] eyeHeights = {1.62};
    /** Box (outline) of the clicked block, in absolute coordinates: minX..maxZ. */
    private double[] againstBox;
    private int faceX;
    private int faceY;
    private int faceZ;
    /** Clicked point relative to the block (0..1), or null if unknown. */
    private double[] cursor;
    private boolean extendedShape;
    private double range = 4.5;
    private double moveX;
    private double moveZ;
    private float yaw;
    private boolean scaffolding;
    private boolean geometry;

    public PlaceInfo(double angle, boolean sprinting, boolean sneaking,
                     boolean jumpedRecently, boolean movedRecently, boolean onSneakBorder) {
        this.angle = angle;
        this.sprinting = sprinting;
        this.sneaking = sneaking;
        this.jumpedRecently = jumpedRecently;
        this.movedRecently = movedRecently;
        this.onSneakBorder = onSneakBorder;
    }

    /** Adds the placement geometry. */
    public PlaceInfo withGeometry(double feetX, double feetY, double feetZ, double[] eyeHeights,
                                  double[] againstBox, int faceX, int faceY, int faceZ,
                                  double[] cursor, boolean extendedShape, double range,
                                  double moveX, double moveZ, float yaw, boolean scaffolding) {
        this.feetX = feetX;
        this.feetY = feetY;
        this.feetZ = feetZ;
        this.eyeHeights = eyeHeights;
        this.againstBox = againstBox;
        this.faceX = faceX;
        this.faceY = faceY;
        this.faceZ = faceZ;
        this.cursor = cursor;
        this.extendedShape = extendedShape;
        this.range = range;
        this.moveX = moveX;
        this.moveZ = moveZ;
        this.yaw = yaw;
        this.scaffolding = scaffolding;
        this.geometry = true;
        return this;
    }

    /** Angle between where the player is looking and the face they placed against, in degrees. */
    public double getAngle() {
        return angle;
    }

    public boolean isSprinting() {
        return sprinting;
    }

    public boolean isSneaking() {
        return sneaking;
    }

    public boolean hasJumpedRecently() {
        return jumpedRecently;
    }

    public boolean hasMovedRecently() {
        return movedRecently;
    }

    /**
     * true if the player is standing exactly on the edge where they would stop
     * when sneaking, but without sneaking.
     */
    public boolean isOnSneakBorder() {
        return onSneakBorder;
    }

    public boolean hasGeometry() {
        return geometry;
    }

    // ---- v8: the moment of the placement packet (Netty thread) ----
    private boolean stamped;
    private int rotationSeq;
    private int flyingSeq;
    private long clientTick;

    /**
     * Sequence numbers taken when the placement packet ARRIVED:
     * the last rotation, the last movement and the client tick. They are used to
     * pick the right rotations for check B, not just the latest ones at random.
     */
    public PlaceInfo withStamp(int rotationSeq, int flyingSeq, long clientTick) {
        this.stamped = true;
        this.rotationSeq = rotationSeq;
        this.flyingSeq = flyingSeq;
        this.clientTick = clientTick;
        return this;
    }

    public boolean isStamped() {
        return stamped;
    }

    // ---- 0.12: the click as the client wrote it (exact floats) ----
    private boolean rawClick;
    private int rawFace = -1;
    private float rawCursorX;
    private float rawCursorY;
    private float rawCursorZ;
    /** 1 = the client says "eyes inside the block", 0 = no, -1 = it does not send it. */
    private int insideBlock = -1;
    /** The clicked block is a full cube (a single 1x1x1 box). */
    private boolean fullCube;

    /**
     * The clicked point and the face EXACTLY AS THEY ARRIVED in the packet
     * (floats, before any server conversion). They are used by the checks
     * on the face plane and on the exact center.
     */
    public PlaceInfo withClick(int face, float cursorX, float cursorY, float cursorZ, int inside) {
        this.rawClick = true;
        this.rawFace = face;
        this.rawCursorX = cursorX;
        this.rawCursorY = cursorY;
        this.rawCursorZ = cursorZ;
        this.insideBlock = inside;
        return this;
    }

    /** true if the clicked block is a full cube (stone, wool, planks...). */
    public PlaceInfo withFullCube(boolean fullCube) {
        this.fullCube = fullCube;
        return this;
    }

    /** 0.12: block made of several boxes (stairs, cauldron, hopper): C does not apply. */
    private boolean irregularShape;

    public PlaceInfo withIrregularShape(boolean irregular) {
        this.irregularShape = irregular;
        return this;
    }

    public boolean isIrregularShape() {
        return irregularShape;
    }

    public boolean hasRawClick() {
        return rawClick;
    }

    /** 0 down, 1 up, 2 north, 3 south, 4 west, 5 east (as in the packet). */
    public int getRawFace() {
        return rawFace;
    }

    public float getRawCursorX() {
        return rawCursorX;
    }

    public float getRawCursorY() {
        return rawCursorY;
    }

    public float getRawCursorZ() {
        return rawCursorZ;
    }

    public int getInsideBlock() {
        return insideBlock;
    }

    public boolean isFullCube() {
        return fullCube;
    }

    // ---- 0.12: the order of the packets in the click's tick (TickTape) ----
    private TickTape.UseStamp tape;
    /** Blocks placed "their own way" (lily pads, frogspawn: use in the air, not a click on a block). */
    private boolean orderExempt;
    private volatile boolean rotationJudged;
    private volatile boolean orderJudged;

    /** The TickTape stamp of the packet that caused the placement (null if missing). */
    public PlaceInfo withTape(TickTape.UseStamp tape, boolean exempt) {
        this.tape = tape;
        this.orderExempt = exempt;
        return this;
    }

    public TickTape.UseStamp getTape() {
        return tape;
    }

    public boolean isOrderExempt() {
        return orderExempt;
    }

    /**
     * 0.12: a real block was in hand. If not, the placement was decided by
     * a plugin (custom blocks like Oraxen: paper in hand, BlockPlaceEvent
     * fired by the plugin) and the client did not predict it: no swing and a
     * use in the air are normal, K and O do not apply.
     */
    private boolean blockItem = true;
    /** Client without tick end: the click's tick already appeared closed once. */
    private boolean closedSeen;

    public PlaceInfo withBlockItem(boolean blockItem) {
        this.blockItem = blockItem;
        return this;
    }

    public boolean isBlockItem() {
        return blockItem;
    }

    public boolean isClosedSeen() {
        return closedSeen;
    }

    public void markClosedSeen() {
        this.closedSeen = true;
    }

    /** 0.12.1: wait rounds beyond the normal limit (tick end held back, see ScaffoldCheck.judgeRotation). */
    private int lateWaits;

    /** One more wait round; returns how many so far. */
    public int lateWait() {
        return ++lateWaits;
    }

    /** B/Q/R already judged: the wait round does not redo them. */
    public boolean isRotationJudged() {
        return rotationJudged;
    }

    public void markRotationJudged() {
        this.rotationJudged = true;
    }

    /** J/K/L/O/P already judged. */
    public boolean isOrderJudged() {
        return orderJudged;
    }

    public void markOrderJudged() {
        this.orderJudged = true;
    }

    public int getRotationSeq() {
        return rotationSeq;
    }

    public int getFlyingSeq() {
        return flyingSeq;
    }

    public long getClientTick() {
        return clientTick;
    }

    public double getFeetX() {
        return feetX;
    }

    public double getFeetY() {
        return feetY;
    }

    public double getFeetZ() {
        return feetZ;
    }

    public double[] getEyeHeights() {
        return eyeHeights;
    }

    public double[] getAgainstBox() {
        return againstBox;
    }

    public int getFaceX() {
        return faceX;
    }

    public int getFaceY() {
        return faceY;
    }

    public int getFaceZ() {
        return faceZ;
    }

    public double[] getCursor() {
        return cursor;
    }

    public boolean isExtendedShape() {
        return extendedShape;
    }

    public double getRange() {
        return range;
    }

    public double getMoveX() {
        return moveX;
    }

    public double getMoveZ() {
        return moveZ;
    }

    public float getYaw() {
        return yaw;
    }

    public boolean isScaffolding() {
        return scaffolding;
    }
}
