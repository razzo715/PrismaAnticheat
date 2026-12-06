package dev.prisma.aimrec;

/** Builds one CSV line field by field; empty fields are just two commas. Numbers only, never quotes. */
final class CsvLine {
    private static final long[] POW10 = {1, 10, 100, 1000, 10_000, 100_000, 1_000_000};

    private final StringBuilder sb = new StringBuilder(384);
    private int fields;

    private void next() {
        if (fields++ > 0) {
            sb.append(',');
        }
    }

    CsvLine text(String v) {
        next();
        sb.append(v);
        return this;
    }

    CsvLine num(long v) {
        next();
        sb.append(v);
        return this;
    }

    CsvLine flag(boolean v) {
        next();
        sb.append(v ? '1' : '0');
        return this;
    }

    /** Exact float (shortest form that reads back the same value): yaw and pitch keep every bit. */
    CsvLine exact(float v) {
        next();
        sb.append(v);
        return this;
    }

    /** Exact double, for the raw mouse deltas. */
    CsvLine exact(double v) {
        next();
        sb.append(v);
        return this;
    }

    /** Fixed decimals (at most 6); NaN or infinite is written as an empty field. */
    CsvLine fixed(double v, int decimals) {
        next();
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return this;
        }
        long scaled = Math.round(Math.abs(v) * POW10[decimals]);
        if (scaled == 0) {
            sb.append('0');
            return this;
        }
        if (v < 0) {
            sb.append('-');
        }
        sb.append(scaled / POW10[decimals]);
        if (decimals > 0) {
            String frac = Long.toString(scaled % POW10[decimals]);
            sb.append('.');
            for (int i = frac.length(); i < decimals; i++) {
                sb.append('0');
            }
            sb.append(frac);
        }
        return this;
    }

    /** Leaves fields empty until the next field written is number {@code column} (0-based). */
    CsvLine skipTo(int column) {
        while (fields < column) {
            next();
        }
        return this;
    }

    String end(int columns) {
        skipTo(columns);
        return sb.toString();
    }
}
