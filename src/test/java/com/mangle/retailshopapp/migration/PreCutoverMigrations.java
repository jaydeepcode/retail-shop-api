package com.mangle.retailshopapp.migration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The real migration directory, minus V13-V19 — what every pre-S6 test's
 * fresh container must see.
 *
 * <p>⚠ {@code out-of-order=false} does not keep V13-V19 out of a FRESH
 * container the way it keeps them out of a database that already has
 * V20-V34 applied. With nothing yet applied, Flyway simply walks every
 * resolved migration ascending, so a target of 27, 28, 29... reaches V13
 * long before it reaches its own slice's work. Every pre-S6 migration and
 * service test in this project relied on V13-V19 simply not existing as
 * files yet to keep its own fresh container clear of cutover work — "V20
 * is the operator merge... V13-V19 must never appear here" is a comment
 * written into several of those tests. That assumption broke the moment
 * this slice added the files: V13 retiring SARAVATE, zeroing negative
 * amt_returned and moving CRDT rows is exactly the kind of change
 * design-domain.md calls "incompatible with the live legacy writer" — and
 * every pre-S6 test's fixture IS that writer's environment, structurally.
 *
 * <p>This gives each of those tests back the environment they were written
 * against: the real migration set, with the reserved cutover block
 * physically absent, the same way production's actual pre-S6 history
 * never had it either.
 */
public final class PreCutoverMigrations {

    private static final Pattern CUTOVER_FILE = Pattern.compile("^V1[3-9]__.*\\.sql$");

    private static volatile Path cachedDirectory;

    private PreCutoverMigrations() {
    }

    /** A filesystem Flyway location string: {@code filesystem:<path>}. */
    public static String location() {
        return "filesystem:" + directory();
    }

    public static synchronized Path directory() {
        if (cachedDirectory != null) {
            return cachedDirectory;
        }
        try {
            Path source = Path.of("src/main/resources/db/migration");
            Path dest = Files.createTempDirectory("pre-cutover-migrations");
            try (Stream<Path> files = Files.list(source)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = file.getFileName().toString();
                    if (name.endsWith(".sql") && !CUTOVER_FILE.matcher(name).matches()) {
                        Files.copy(file, dest.resolve(name));
                    }
                }
            }
            cachedDirectory = dest;
            return dest;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
