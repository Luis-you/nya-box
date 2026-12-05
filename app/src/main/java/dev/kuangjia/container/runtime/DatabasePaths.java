package dev.kuangjia.container.runtime;

import java.io.File;
import java.io.IOException;

/** Database names differ from ordinary Context file names: AndroidX passes absolute paths. */
public final class DatabasePaths {
    private DatabasePaths() {}

    public static File resolve(File dataDirectory, String name, String operation) {
        String category = name != null && new File(name).isAbsolute() ? "absolute" : "relative-name";
        if (name == null || name.isEmpty() || name.indexOf('\0') >= 0)
            throw invalid(operation, category, "empty name or NUL");
        File requested = new File(name);
        if (!requested.isAbsolute() && (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")))
            throw invalid(operation, "relative-path", "expected a simple database name");
        if (name.endsWith(File.separator)) throw invalid(operation, category, "expected a file, not a directory");
        try {
            File root = dataDirectory.getCanonicalFile();
            File candidate = (requested.isAbsolute() ? requested : new File(new File(root, "databases"), name)).getCanonicalFile();
            if (candidate.equals(root) || !candidate.toPath().startsWith(root.toPath()))
                throw invalid(operation, category, "outside current guest data directory");
            if (candidate.isDirectory()) throw invalid(operation, category, "path is a directory");
            return candidate;
        } catch (IOException e) {
            throw new IllegalArgumentException(operation + " [" + category + "]: cannot canonicalize database path", e);
        }
    }

    private static IllegalArgumentException invalid(String operation, String category, String reason) {
        return new IllegalArgumentException(operation + " [" + category + "]: " + reason);
    }
}
