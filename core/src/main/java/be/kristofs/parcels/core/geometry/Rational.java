package be.kristofs.parcels.core.geometry;

import java.math.BigInteger;

/** An exact fraction n / d with d > 0, reduced. Internal: parameters along segments. */
record Rational(BigInteger n, BigInteger d) implements Comparable<Rational> {

  static final Rational ZERO = new Rational(BigInteger.ZERO, BigInteger.ONE);
  static final Rational ONE = new Rational(BigInteger.ONE, BigInteger.ONE);

  Rational {
    if (d.signum() == 0) {
      throw new ArithmeticException("zero denominator");
    }
    if (d.signum() < 0) {
      n = n.negate();
      d = d.negate();
    }
    BigInteger g = n.gcd(d);
    if (!g.equals(BigInteger.ONE) && g.signum() != 0) {
      n = n.divide(g);
      d = d.divide(g);
    }
  }

  static Rational of(long n, long d) {
    return new Rational(BigInteger.valueOf(n), BigInteger.valueOf(d));
  }

  Rational plus(long k) {
    return new Rational(n.add(d.multiply(BigInteger.valueOf(k))), d);
  }

  Rational minus(long k) {
    return plus(-k);
  }

  /** The largest integer at most this value (path parameters fit an int). */
  int floor() {
    return n.subtract(n.mod(d)).divide(d).intValueExact();
  }

  /** The smallest integer at least this value. */
  int ceil() {
    return -negate().floor();
  }

  Rational negate() {
    return new Rational(n.negate(), d);
  }

  Rational midpoint(Rational other) {
    return new Rational(
        n.multiply(other.d).add(other.n.multiply(d)), d.multiply(other.d).shiftLeft(1));
  }

  @Override
  public int compareTo(Rational other) {
    return n.multiply(other.d).compareTo(other.n.multiply(d));
  }
}
