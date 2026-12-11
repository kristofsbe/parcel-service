package be.kristofs.parcels.canary;

import java.util.ArrayList;
import java.util.List;

/** Known-bad: a javac raw type warning must fail the build (failOnWarning). */
final class RawTypeCanary {

  @SuppressWarnings("unchecked")
  List<String> names() {
    List raw = new ArrayList<String>();
    return raw;
  }
}
