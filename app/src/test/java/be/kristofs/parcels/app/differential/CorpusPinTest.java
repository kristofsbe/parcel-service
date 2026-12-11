package be.kristofs.parcels.app.differential;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The differential test reads the fixtures only through the pin; a changed file is refused. */
class CorpusPinTest {

  private static final Path ROOT = Corpus.repoRoot();

  @TempDir Path tmp;

  @Test
  void theCommittedReleaseMatchesThePin() {
    assertThat(Corpus.verifyPin(ROOT)).isEmpty();
    Corpus corpus = Corpus.load(ROOT);
    assertThat(corpus.cases().keySet())
        .containsExactlyInAnyOrder(
            "grid.json",
            "validate.json",
            "cut.json",
            "split-plan.json",
            "divide.json",
            "neighbour-cut.json",
            "roundtrip.json");
  }

  @Test
  void aChangedResultsFileFailsThePin() throws IOException {
    Path copy = copyRelease();
    Path results = copy.resolve(Corpus.RESULTS);
    Files.writeString(
        results,
        Files.readString(results).replace("\"20000000000\"", "\"20000000001\""),
        StandardCharsets.UTF_8);

    assertThat(Corpus.verifyPin(copy))
        .singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
        .startsWith(Corpus.RESULTS + " sha256 is ")
        .contains(Corpus.PINS + " pins 96915526");
    assertThatThrownBy(() -> Corpus.load(copy)).hasMessageContaining("fixture pin check failed");
  }

  @Test
  void resultsForOtherFixturesFailEvenWhenRepinned() throws IOException {
    Path copy = copyRelease();
    Path results = copy.resolve(Corpus.RESULTS);
    String text = Files.readString(results);
    Files.writeString(
        results,
        text.replace("\"fixturesVersion\": \"0.2.0\"", "\"fixturesVersion\": \"0.1.1\"")
            .replace(
                "8a2771c6b9cf6f5d542887292541de1d31a04636dfd86f1a657ccfb0fe741d49",
                "0000000000000000000000000000000000000000000000000000000000000000"),
        StandardCharsets.UTF_8);
    repin(copy, Corpus.RESULTS);

    assertThat(Corpus.verifyPin(copy))
        .anyMatch(p -> p.startsWith("fixturesVersion: results.json says '0.1.1'"))
        .anyMatch(p -> p.startsWith("fixturesSha256[validate.json]: results.json says 0000"))
        .hasSize(2);
  }

  @Test
  void aCommittedCaseFileThatDiffersFromTheTarballFails() throws IOException {
    Path copy = copyRelease();
    Files.writeString(
        copy.resolve(Corpus.RELEASE).resolve("fixtures/cut.json"), "{}", StandardCharsets.UTF_8);

    assertThat(Corpus.verifyPin(copy))
        .containsExactly("committed fixtures/cut.json differs from the tarball");
  }

  private Path copyRelease() throws IOException {
    Path release = ROOT.resolve(Corpus.RELEASE);
    try (Stream<Path> files = Files.walk(release)) {
      for (Path f : files.toList()) {
        Path target = tmp.resolve(ROOT.relativize(f).toString());
        if (Files.isDirectory(f)) {
          Files.createDirectories(target);
        } else {
          Files.copy(f, target);
        }
      }
    }
    Files.createDirectories(tmp.resolve("lint"));
    Files.copy(ROOT.resolve(Corpus.PINS), tmp.resolve(Corpus.PINS));
    return tmp;
  }

  private static void repin(Path root, String file) throws IOException {
    Path pins = root.resolve(Corpus.PINS);
    String sha = Corpus.sha256(Files.readAllBytes(root.resolve(file)));
    StringBuilder out = new StringBuilder();
    for (String line : Files.readAllLines(pins)) {
      out.append(line.endsWith("  " + file) ? sha + "  " + file : line).append('\n');
    }
    Files.writeString(pins, out.toString(), StandardCharsets.UTF_8);
  }
}
