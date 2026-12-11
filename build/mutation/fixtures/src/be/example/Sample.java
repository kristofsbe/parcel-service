package be.example;

// Source for the mutation checker test (build/mutation/test.sh); never compiled.
final class Sample {
  static boolean tooSmall(long twiceArea, long min) {
    return twiceArea < min;
  }

  static boolean twoPieces(int pieces) {
    return pieces != 2;
  }
}
