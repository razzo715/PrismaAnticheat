package dev.prisma.ac.physics;

/** 0.12.1: whoever can tell which block is there (the server on the main thread, the test world in the bench). */
public interface BlockSource {

    /** The block at (x, y, z); {@link CellInfo#UNLOADED} if unknown (chunk not loaded). */
    CellInfo cell(int x, int y, int z);
}
