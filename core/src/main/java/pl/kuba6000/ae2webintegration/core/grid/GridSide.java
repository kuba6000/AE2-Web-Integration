package pl.kuba6000.ae2webintegration.core.grid;

/** Attachment face of an AE2 part, or NONE for a full block. Names are stored in SQLite and sent over HTTP. */
public enum GridSide {
    NONE,
    DOWN,
    UP,
    NORTH,
    SOUTH,
    WEST,
    EAST
}
