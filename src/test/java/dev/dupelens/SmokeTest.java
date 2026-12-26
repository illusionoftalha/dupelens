package dev.dupelens;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Dependency-free integration checks; run with scripts/test.ps1 or scripts/test.sh. */
public final class SmokeTest {
    private record CliResult(int exitCode, String output) {}

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static String sizeLabel(long bytes) { return Main.readable(bytes); }

    private static CliResult runCli(String... args) throws Exception {
        return runApp(Main.class, args);
    }

    private static CliResult runApp(Class<?> app, String... args) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        List<String> command = new ArrayList<>();
        command.add(java.toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(app.getName());
        command.addAll(Arrays.asList(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new CliResult(process.waitFor(), output);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("dupelens-test");
        try {
            for (Class<?> app : List.of(Main.class, Review.class)) {
                CliResult version = runApp(app, "--version");
                check(version.exitCode() == 0 && version.output().strip().equals("DupeLens development"),
                        "unpackaged version must exit without scanning or starting a session: " + version.output());
                check(runApp(app, "--version", "unexpected").exitCode() != 0,
                        "version option with extra arguments must be rejected");
            }
            Files.writeString(root.resolve("one.txt"), "same");
            Files.writeString(root.resolve("two.txt"), "same");
            Files.writeString(root.resolve("different.txt"), "diff");
            Files.createFile(root.resolve("empty1"));
            Files.createFile(root.resolve("empty2"));
            var scan = Main.scan(root);
            check(scan.groups().size() == 2, "same-size different contents must not match");
            check(scan.groups().get(0).reclaimable() == 4, "reclaimable bytes");
            check(scan.files() == 5, "file count");
            check(Files.readString(root.resolve("one.txt")).equals("same"), "source preserved");
            String html = Main.html(new Main.Scan(List.of(), List.of("<script> & " + (char) 34), 0));
            check(!html.contains("<script>"), "HTML escaping");
            check(html.contains("&lt;script&gt;"), "escaped warning");
            check(html.contains("No duplicates found."), "empty report");
            String report = Main.html(new Main.Scan(List.of(
                new Main.Group(1887436, List.of(Path.of("hero&.png"), Path.of("backup.png")))),
                List.of(), 12480));
            check(report.contains("<details open>"), "expandable group");
            check(report.contains("hero&amp;.png"), "escaped filename and path");
            check(report.contains("12,480"), "formatted scan count");
            check(report.contains("1.8 MiB"), "readable redundant size");
            check(sizeLabel(1023).equals("1023 B"), "bytes below one KiB keep the byte unit");
            check(sizeLabel(1024).equals("1.0 KiB"), "one KiB boundary");
            check(sizeLabel(1024 * 1024).equals("1.0 MiB"), "one MiB boundary");
            check(sizeLabel(1024 * 1024 - 1).equals("1024.0 KiB"), "just below one MiB stays KiB");
            check(report.contains("2 files"), "group file count");
            check(!report.contains("<script") && !report.contains("src=\"http"), "offline report");
            List<String> iterationWarnings = new ArrayList<>();
            FileVisitor<Path> visitor = Main.scanVisitor(root, List.of(), List.of(), new TreeMap<>(),
                    iterationWarnings, new HashSet<>(), new long[]{0});
            Path failedDirectory = root.resolve("unreadable");
            check(visitor.postVisitDirectory(failedDirectory, new java.io.IOException("input/output error"))
                    == FileVisitResult.CONTINUE, "directory iteration failure must continue");
            check(iterationWarnings.equals(List.of(failedDirectory + ": input/output error")),
                    "directory iteration failure warning");
            visitor.postVisitDirectory(root, null);
            check(iterationWarnings.size() == 1, "a normal directory completion adds no warning");
            try { Main.scan(root.resolve("missing")); throw new AssertionError("missing directory accepted"); }
            catch (java.io.IOException expected) { }
            try {
                Files.createLink(root.resolve("hardlink"), root.resolve("one.txt"));
                check(Main.scan(root).groups().get(0).files().size() == 2, "hard links counted twice");
            } catch (UnsupportedOperationException | java.io.IOException ignored) { }

            Path input = root.resolve("cli input with spaces");
            Files.createDirectory(input);
            Path firstInput = input.resolve("first file.txt");
            Path secondInput = input.resolve("second file.txt");
            byte[] inputBytes = "identical input bytes".getBytes(StandardCharsets.UTF_8);
            Files.write(firstInput, inputBytes);
            Files.write(secondInput, inputBytes);

            Path existingReport = root.resolve("existing report.html");
            byte[] existingBytes = "keep this existing report\n".getBytes(StandardCharsets.UTF_8);
            Files.write(existingReport, existingBytes);
            CliResult existing = runCli(input.toString(), "--html", existingReport.toString());
            check(existing.exitCode() != 0, "existing report must make CLI exit nonzero: " + existing.output());
            check(Arrays.equals(Files.readAllBytes(existingReport), existingBytes), "existing report must remain byte-for-byte unchanged");

            Path duplicateReport = root.resolve("duplicate option report.html");
            CliResult duplicateOption = runCli(input.toString(), "--html", existingReport.toString(), "--html", duplicateReport.toString());
            check(duplicateOption.exitCode() != 0, "duplicate report options must be rejected");
            check(Arrays.equals(Files.readAllBytes(existingReport), existingBytes) && !Files.exists(duplicateReport),
                    "duplicate options must preserve both report destinations");

            Path linkTarget = root.resolve("symlink target.txt");
            Path reportLink = root.resolve("symlink report.html");
            Files.writeString(linkTarget, "preserve this target");
            boolean linkAvailable = false;
            try {
                Files.createSymbolicLink(reportLink, linkTarget.getFileName());
                linkAvailable = true;
            } catch (UnsupportedOperationException | java.io.IOException | SecurityException e) {
                System.out.println("Report symlink fixture unavailable on this platform: " + e.getClass().getSimpleName());
            }
            if (linkAvailable) {
                CliResult symlinkReport = runCli(input.toString(), "--html", reportLink.toString());
                check(symlinkReport.exitCode() != 0, "report symlink must not be replaced");
                check(Files.isSymbolicLink(reportLink) && Files.readSymbolicLink(reportLink).equals(linkTarget.getFileName()),
                        "report symlink changed");
                check(Files.readString(linkTarget).equals("preserve this target"), "report symlink target changed");
            }

            byte[] firstBefore = Files.readAllBytes(firstInput);
            CliResult samePath = runCli(input.toString(), "--html", firstInput.toString());
            check(samePath.exitCode() != 0, "input path used as report must make CLI exit nonzero: " + samePath.output());
            check(Arrays.equals(Files.readAllBytes(firstInput), firstBefore), "input path used as report must remain unchanged");

            Path freshReport = root.resolve("fresh report.html");
            CliResult fresh = runCli(input.toString(), "--html", freshReport.toString());
            check(fresh.exitCode() == 0, "fresh report should succeed: " + fresh.output());
            check(Files.isRegularFile(freshReport), "fresh report should be created");
            check(Files.readString(freshReport).contains("Duplicate review"), "fresh report should contain the HTML report");

            CliResult missingDirectory = runCli(root.resolve("missing input directory").toString());
            check(missingDirectory.exitCode() != 0, "missing directory should make CLI exit nonzero");
            CliResult invalidArguments = runCli(input.toString(), "--html");
            check(invalidArguments.exitCode() != 0, "invalid arguments should make CLI exit nonzero");
            check(Arrays.equals(Files.readAllBytes(firstInput), inputBytes), "first scanned file must remain unchanged");
            check(Arrays.equals(Files.readAllBytes(secondInput), inputBytes), "second scanned file must remain unchanged");
            Path globRoot = Files.createDirectory(root.resolve("glob fixtures"));
            for (String name : List.of("root.tmp", "nested/a.tmp", "nested/deep/b.tmp", "nested/deep/c.TMP",
                    "old backups/a.txt", "nested/old backups/b.txt", "copy 1.txt", "copy 10.txt", "literal[1]")) {
                Path file = globRoot.resolve(name);
                Files.createDirectories(file.getParent());
                Files.writeString(file, "same");
            }
            check(Main.scan(globRoot).files() == 9, "no globs by default");
            Path globReport = root.resolve("globs.html");
            CliResult globbed = runCli(globRoot.toString(), "--exclude-glob", "**/*.tmp",
                    "--exclude-glob", "old backups", "--exclude-glob", "copy ?.txt",
                    "--exclude-glob", "literal[1]", "--html", globReport.toString());
            check(globbed.exitCode() == 0 && globbed.output().contains("Scanned 3 files")
                    && globbed.output().contains("3 copies"), "glob counts: " + globbed.output());
            String globHtml = Files.readString(globReport);
            check(globHtml.contains("copy 10.txt") && globHtml.contains("c.TMP") && globHtml.contains("b.txt")
                    && !globHtml.contains("a.txt") && !globHtml.contains(".tmp"), "root-relative glob report");
            check(!new Main.Glob("*.tmp").matches(Path.of("nested/a.tmp")), "* crossed a separator");
            check(new Main.Glob("**/a/**/b?").matches(Path.of("x/a/y/z/b1")), "multiple **");
            for (String bad : List.of("", " ", "/path", "C:/abs", "a\\b", "a//b", "./dir", "dir/..",
                    "dir/", "a**", "**b", "***")) {
                try {
                    Main.options(new String[] {globRoot.toString(), "--exclude-glob", bad}, true);
                    throw new AssertionError("accepted glob: " + bad);
                } catch (IllegalArgumentException expected) {}
            }
            check(runCli(globRoot.toString(), "--exclude-glob").exitCode() != 0, "missing glob accepted");

            Path excludedInput = Files.createDirectory(root.resolve("exclusion fixtures"));
            for (String name : List.of("keep.txt", "copy.txt", ".git/hidden.txt", "nested/.git/hidden.txt",
                    "node_modules/package.txt", "nested/cache/hidden.txt", "cache/keep.txt", "nested/cache2/keep.txt")) {
                Path file = excludedInput.resolve(name);
                Files.createDirectories(file.getParent());
                Files.writeString(file, "same");
            }
            check(Main.scan(excludedInput).files() == 8, "default scan must not hide folders");
            var filtered = Main.scan(excludedInput, List.of(Path.of(".git"), Path.of("node_modules"), Path.of("nested/cache")));
            check(filtered.files() == 4, "excluded subtrees must not contribute to scan counts");
            check(filtered.groups().size() == 1 && filtered.groups().get(0).files().size() == 4,
                    "excluded copies must not contribute to duplicate groups");
            check(filtered.groups().get(0).files().contains(excludedInput.resolve("cache/keep.txt").toAbsolutePath()),
                    "relative exclusion must not match the same folder elsewhere");
            check(filtered.groups().get(0).files().contains(excludedInput.resolve("nested/cache2/keep.txt").toAbsolutePath()),
                    "relative exclusion must not match a name prefix");
            check(Main.scan(excludedInput, List.of(Path.of("keep.txt"))).files() == 8,
                    "folder exclusions must not exclude a regular file");
            check(Main.scan(excludedInput.resolve(".git"), List.of(Path.of(".git"))).files() == 1,
                    "explicit scan root must not exclude itself");
            for (String invalid : List.of("", " ", ".", "..", "nested/../cache", "/absolute", "C:\\cache", "*.tmp")) {
                try { Main.options(new String[] {excludedInput.toString(), "--exclude", invalid}, true);
                    throw new AssertionError("invalid exclusion accepted: " + invalid);
                } catch (IllegalArgumentException expected) { }
            }
            check(Main.options(new String[] {excludedInput.toString(), "--exclude", "nested\\cache"}, false)
                    .exclusions().equals(List.of(Path.of("nested/cache"))), "portable path separators");
            Path filteredReport = root.resolve("filtered report.html");
            CliResult excluded = runCli(excludedInput.toString(), "--exclude", ".git", "--html", filteredReport.toString(),
                    "--exclude", "node_modules", "--exclude", "nested/cache");
            check(excluded.exitCode() == 0 && excluded.output().contains("Scanned 4 files"),
                    "CLI must apply repeated exclusions alongside HTML output: " + excluded.output());
            check(!Files.readString(filteredReport).contains("hidden.txt"), "excluded paths leaked into report");
            check(runCli(excludedInput.toString(), "--exclude").exitCode() != 0, "missing exclusion value accepted");
            check(runCli(excludedInput.toString(), "--unknown", "folder").exitCode() != 0, "unknown option accepted");
            try { Main.options(new String[] {excludedInput.toString(), "--html", "report.html"}, false);
                throw new AssertionError("browser review accepted a CLI-only option");
            } catch (IllegalArgumentException expected) { }
            System.out.println("All integration checks passed.");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
