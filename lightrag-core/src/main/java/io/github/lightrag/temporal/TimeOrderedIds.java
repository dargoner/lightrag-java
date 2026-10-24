package io.github.lightrag.temporal;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Time-ordered UUIDv7 generator for assertion IDs.
 */
public final class TimeOrderedIds {

    private TimeOrderedIds() {
    }

    public static UUID next() {
        long timestamp = System.currentTimeMillis();
        long randomA = ThreadLocalRandom.current().nextLong() & 0x0FFFL;
        long randomB = ThreadLocalRandom.current().nextLong() & 0x3FFFFFFFFFFFFFFFL;
        long mostSignificant = (timestamp << 16) | 0x7000L | randomA;
        long leastSignificant = 0x8000000000000000L | randomB;
        return new UUID(mostSignificant, leastSignificant);
    }

    public static String nextString() {
        return next().toString();
    }
}
