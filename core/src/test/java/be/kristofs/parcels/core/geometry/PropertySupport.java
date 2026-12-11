package be.kristofs.parcels.core.geometry;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.locationtech.jts.geom.Geometry;

/**
 * Seeds and failure reporting for the property tests (own seeded generator, no library).
 *
 * <p>Each property runs {@link #CASES_PER_SEED} cases for each of the fixed seeds and one extra
 * seed. {@code PROPERTY_CASES_PER_SEED} from the environment raises the count for the long run in
 * the release workflow; it cannot go below the default. The extra seed is {@code PROPERTY_SEED}
 * from the environment if set, a fixed value when {@code CI} is set (so CI is deterministic),
 * otherwise the clock. Both are printed. Case {@code i} of seed {@code s} uses its own generator
 * derived from (s, i), so a failure message with seed and case index pins the input; it also
 * carries the WKT of every geometry involved.
 */
final class PropertySupport {

  static final long[] FIXED_SEEDS = {1L, 2L, 3L, 4L};

  /** 4 fixed seeds x 5,000 = 20,000 cases per property in CI, plus one extra seed. */
  static final int DEFAULT_CASES_PER_SEED = 5_000;

  /** {@link #DEFAULT_CASES_PER_SEED}, or more from {@code PROPERTY_CASES_PER_SEED}. */
  static final int CASES_PER_SEED = casesPerSeed();

  private static final long EXTRA_SEED = extraSeed();

  private PropertySupport() {}

  private static int casesPerSeed() {
    String fromEnv = System.getenv("PROPERTY_CASES_PER_SEED");
    int cases = DEFAULT_CASES_PER_SEED;
    String source = "default";
    if (fromEnv != null && !fromEnv.isBlank()) {
      cases = Integer.parseInt(fromEnv.trim());
      source = "PROPERTY_CASES_PER_SEED";
      if (cases < DEFAULT_CASES_PER_SEED) {
        throw new IllegalArgumentException(
            "PROPERTY_CASES_PER_SEED=" + cases + " is below the default " + DEFAULT_CASES_PER_SEED);
      }
    }
    System.out.println(
        "property tests: cases per seed = "
            + cases
            + " ("
            + source
            + "), "
            + (FIXED_SEEDS.length + 1)
            + " seeds");
    return cases;
  }

  private static long extraSeed() {
    String fromEnv = System.getenv("PROPERTY_SEED");
    long seed;
    String source;
    if (fromEnv != null && !fromEnv.isBlank()) {
      seed = Long.parseLong(fromEnv.trim());
      source = "PROPERTY_SEED";
    } else if (System.getenv("CI") != null) {
      seed = 20_261_211L;
      source = "fixed for CI";
    } else {
      seed = System.nanoTime();
      source = "clock";
    }
    System.out.println(
        "property tests: extra seed = "
            + seed
            + " ("
            + source
            + "); replay with PROPERTY_SEED="
            + seed);
    return seed;
  }

  /** Fixed seeds plus the extra seed. */
  static Stream<Long> seeds() {
    List<Long> all = new ArrayList<>();
    for (long s : FIXED_SEEDS) {
      all.add(s);
    }
    all.add(EXTRA_SEED);
    return all.stream();
  }

  /** Independent generator for one case. */
  static SplittableRandom caseRandom(long seed, int caseIndex) {
    return new SplittableRandom(seed * 0x9E3779B97F4A7C15L + caseIndex);
  }

  /** Context of one case: seed, index and the geometries to print on failure. */
  static final class Case {
    final long seed;
    final int index;
    private final List<String> labels = new ArrayList<>();

    Case(long seed, int index) {
      this.seed = seed;
      this.index = index;
    }

    Case with(String label, @Nullable Object value) {
      labels.add(label + " = " + describe(value));
      return this;
    }

    void check(boolean condition, String property) {
      if (!condition) {
        Assertions.fail(message(property));
      }
    }

    void check(boolean condition, Supplier<String> property) {
      if (!condition) {
        Assertions.fail(message(property.get()));
      }
    }

    String message(String property) {
      StringBuilder sb = new StringBuilder();
      sb.append("property failed: ").append(property).append('\n');
      sb.append("seed = ").append(seed).append(", case = ").append(index);
      sb.append(" (replay: PROPERTY_SEED=").append(seed).append(")\n");
      for (String l : labels) {
        sb.append(l).append('\n');
      }
      return sb.toString();
    }

    private static String describe(@Nullable Object value) {
      if (value instanceof Geometry g) {
        return g.toText();
      }
      if (value instanceof List<?> list) {
        StringBuilder sb = new StringBuilder("[");
        for (Object o : list) {
          if (sb.length() > 1) {
            sb.append(", ");
          }
          sb.append(describe(o));
        }
        return sb.append(']').toString();
      }
      return String.valueOf(value);
    }
  }
}
