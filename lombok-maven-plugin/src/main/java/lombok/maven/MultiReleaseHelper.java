package lombok.maven;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.plugin.logging.Log;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toUnmodifiableList;

final class MultiReleaseHelper {
    private MultiReleaseHelper() {
    }

    public static Path flattenIfMultiRelease(Log log, Path input, String release, Path tempDir) throws IOException {
        if (Files.isRegularFile(input) && input.getFileName().toString().endsWith(".jar")) {
            try (final JarFile jarFile = new JarFile(input.toFile())) {
                if (jarFile.isMultiRelease()) {
                    log.debug("Found multi-release jar file: " + input + "; flattening for delombok processing.");
                    final Path outputFile = Files.createTempFile(tempDir, getBaseName(input), ".jar");
                    writeFlattenedMultiReleaseArchive(log, new JarArchive(jarFile), release, outputFile);
                    return outputFile;
                }
            }
        } else if (Files.isDirectory(input)) {
            if (isMultiReleaseFolder(input)) {
                log.debug("Found multi-release exploded folder: " + input + "; flattening for delombok processing.");
                final Path outputFolder = Files.createTempDirectory(tempDir, getBaseName(input));
                writeFlattenedMultiReleaseArchive(log, new DeflatedArchive(input), release, outputFolder);
                return outputFolder;
            }
        }
        return input;
    }

    private static int determineTargetMultiReleaseVersion(String release) {
        // If user configured maven.compiler.release, respect it.
        // It's normally just a single integer (e.g., "8", "11", "17"). If it's non-numeric, ignore.
        if (StringUtils.isNotBlank(release)) {
            try {
                return Integer.parseInt(release.trim());
            } catch (NumberFormatException ignore) {
                // fall through to runtime version
            }
        }
        // Runtime Java feature version (9+ -> 9, 17, 21, etc.)
        try {
            return Runtime.version().feature();
        } catch (Throwable t) {
            // 9 is first version with JPMS modules
            return 9;
        }
    }

    private static String getBaseName(Path path) {
        final String fileName = path.getFileName().toString();
        final int extensionIndex = fileName.lastIndexOf(".");
        return extensionIndex > 0 ? fileName.substring(0, extensionIndex) : fileName;
    }

    private static boolean isInteger(String string) {
        try {
            Integer.parseInt(string);
            return true;
        } catch (NumberFormatException ignore) {
            return false;
        }
    }

    /**
     * Checks if the folder contains multi-release structure ({@code META-INF/versions/<v>})
     * @param folder The folder to check
     * @return True if multi-release structure is found
     */
    private static boolean isMultiReleaseFolder(Path folder) throws IOException {
        // check if META-INF/versions exists
        final Path versions = folder.resolve("META-INF").resolve("versions");
        if (!Files.exists(versions) || !Files.isDirectory(versions)) {
            return false;
        }
        // check if there is at least one versioned subfolder
        try (final Stream<Path> stream = Files.list(versions)) {
            return stream.anyMatch(path -> Files.isDirectory(path) && isInteger(path.getFileName().toString()));
        }
    }

    private static boolean isSignatureRelated(String name) {
        final String upper = name.toUpperCase();
        if (!upper.startsWith("META-INF/")) {
            return false;
        }
        return upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC");
    }

    /**
     * Finds all available multi-release versions in the given JAR up to the given target version. The result
     * is always sorted, starting with the lowest version. So for example,
     * if the JAR files contains
     * <pre>
     * META-INF/versions/9/...
     * META-INF/versions/11/...
     * META-INF/versions/15/...
     * </pre>
     * <p>
     * Then for target version 8, this method will return []. For target version 10, it will return [9]. For target
     * version 11, this method will return [9, 11]. For target version 15 and higher, it will return [9, 11, 15].
     *
     * @param archive The archive to analyze
     * @param target  The target version
     * @return List of available multi-release versions up to the target version
     */
    private static <Entry> List<Integer> listAvailableMultiReleaseVersionsUpTo(Archive<Entry> archive, int target) throws IOException {
        final List<Integer> versions = new ArrayList<>();
        for (final Entry entry : archive.getEntries()) {
            final String name = archive.getName(entry);
            if (!name.startsWith("META-INF/versions/")) {
                continue;
            }

            // name is META-INF/versions/<v>/...
            final int start = "META-INF/versions/".length();
            final int slash = name.indexOf('/', start);
            if (slash <= start) {
                continue;
            }

            final String versionString = name.substring(start, slash);
            try {
                final int version = Integer.parseInt(versionString);
                if (version <= target && !versions.contains(version)) {
                    versions.add(version);
                }
            } catch (NumberFormatException ignore) {
                // ignore weird entries
            }
        }

        // Apply in ascending order so later versions override earlier ones (9 overrides base, 11 overrides 9, etc.)
        versions.sort(Comparator.naturalOrder());

        return versions;
    }

    private static <Entry> void writeFlattenedMultiReleaseArchive(Log log, Archive<Entry> archive, String release, Path output) throws IOException {
        // Find target version against which to flatten (all META-INF/versions/<v>/ with v &lt;= target are applied)
        final int targetMrVersion = determineTargetMultiReleaseVersion(release);
        if (log != null && log.isDebugEnabled()) {
            log.debug("Flattening multi-release JAR: " + archive.getRootPath() + " for MR version " + targetMrVersion);
        }

        // Ensure we have a manifest. Remove Multi-Release from Manifest if present.
        Manifest manifest = archive.getManifest();
        if (manifest == null) {
            manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        }
        final Attributes main = manifest.getMainAttributes();
        main.remove("Multi-Release");

        // Map of output-entry-name -> source ArchiveEntry to copy from.
        // LinkedHashMap keeps deterministic insertion order (base first, then overlays).
        final Map<String, Entry> selected = new LinkedHashMap<>();

        // 1) copy base entries (excluding versioned tree)
        for (final Entry entry : archive.getEntries()) {
            final String name = archive.getName(entry);

            // skip directories; JarOutputStream will create them as needed
            if (archive.isDirectory(entry)) {
                continue;
            }

            // exclude MR versioned entries for now
            if (name.startsWith("META-INF/versions/")) {
                continue;
            }

            // We'll write the manifest via JarOutputStream(manifest), so skip raw one
            if ("META-INF/MANIFEST.MF".equalsIgnoreCase(name)) {
                continue;
            }

            // If we rewrite the jar, signatures become invalid; drop them.
            if (isSignatureRelated(name)) {
                continue;
            }

            selected.put(name, entry);
        }

        // 2) overlay entries from META-INF/versions/<v>/ for all v <= targetMrVersion
        final List<Integer> versionsToApply = listAvailableMultiReleaseVersionsUpTo(archive, targetMrVersion);
        for (final int version : versionsToApply) {
            final String prefix = "META-INF/versions/" + version + "/";
            for (final Entry entry : archive.getEntries()) {
                final String name = archive.getName(entry);
                if (archive.isDirectory(entry)) {
                    continue;
                }
                if (!name.startsWith(prefix)) {
                    continue;
                }

                final String outName = name.substring(prefix.length());
                // Exclude nested manifests
                if ("META-INF/MANIFEST.MF".equalsIgnoreCase(outName)) {
                    continue;
                }
                // Exclude signatures (since they won't be valid anymore as we modify the JAR)
                if (isSignatureRelated(outName)) {
                    continue;
                }

                selected.put(outName, entry); // overlay
            }
        }

        // 3) write resulting jar
        try (final ArchiveWriter<Entry> writer = archive.newWriter(output, manifest)) {
            for (final Map.Entry<String, Entry> mapEntry : selected.entrySet()) {
                final String outName = mapEntry.getKey();
                final Entry inputEntry = mapEntry.getValue();
                final Entry outputEntry = archive.newEntry(outName);
                archive.copyMetadata(inputEntry, outputEntry);
                try (final var input = archive.getInputStream(inputEntry)) {
                    writer.putNextEntry(outputEntry, input);
                }
            }
        }
    }

    private interface Archive<Entry> {
        void copyMetadata(Entry inputEntry, Entry outputEntry) throws IOException;

        Iterable<Entry> getEntries() throws IOException;

        InputStream getInputStream(Entry entry) throws IOException;

        Manifest getManifest() throws IOException;

        String getName(Entry entry);

        Path getRootPath();

        boolean isDirectory(Entry entry);

        Entry newEntry(String name);

        ArchiveWriter<Entry> newWriter(Path output, Manifest manifest) throws IOException;
    }

    private interface ArchiveWriter<Entry> extends AutoCloseable {
        @Override
        void close() throws IOException;

        void putNextEntry(Entry outputEntry, InputStream input) throws IOException;
    }

    private final static class DeflatedArchive implements Archive<Path> {
        private final Manifest manifest;
        private final Path root;

        private DeflatedArchive(Path root) throws IOException {
            this.root = root.toAbsolutePath();
            final Path manifestFile = root.resolve("META-INF").resolve("MANIFEST.MF");
            if (Files.exists(manifestFile)) {
                try (final InputStream input = Files.newInputStream(manifestFile)) {
                    this.manifest = new Manifest(input);
                }
            } else {
                this.manifest = null;
            }
        }

        @Override
        public void copyMetadata(Path inputEntry, Path outputEntry) {
            try {
                Files.setLastModifiedTime(outputEntry, Files.getLastModifiedTime(inputEntry));
                Files.setOwner(outputEntry, Files.getOwner(inputEntry));
                Files.setPosixFilePermissions(outputEntry, Files.getPosixFilePermissions(inputEntry));
            } catch (IOException ignore) {
                // ignore
            }
        }

        @Override
        public Iterable<Path> getEntries() throws IOException {
            try (final Stream<Path> stream = Files.walk(root)) {
                return stream.collect(toUnmodifiableList());
            }
        }

        @Override
        public InputStream getInputStream(Path path) throws IOException {
            return Files.newInputStream(path);
        }

        @Override
        public Manifest getManifest() {
            return manifest;
        }

        @Override
        public String getName(Path path) {
            return root.relativize(path).toString().replace('\\', '/');
        }

        @Override
        public Path getRootPath() {
            return root;
        }

        @Override
        public boolean isDirectory(Path path) {
            return Files.isDirectory(path);
        }

        @Override
        public Path newEntry(String name) {
            return root.resolve(name);
        }

        @Override
        public ArchiveWriter<Path> newWriter(Path output, Manifest manifest) throws IOException {
            if (manifest != null) {
                final Path manifestFile = output.resolve("META-INF").resolve("MANIFEST.MF");
                Files.createDirectories(manifestFile.getParent());
                Files.copy(manifestFile, output, StandardCopyOption.REPLACE_EXISTING);
            }
            return new DeflatedWriter();
        }

        private final static class DeflatedWriter implements ArchiveWriter<Path> {
            DeflatedWriter() {}

            @Override
            public void close() {
                // nothing to do
            }

            @Override
            public void putNextEntry(Path outputEntry, InputStream inputStream) throws IOException {
                Files.createDirectories(outputEntry.getParent());
                Files.copy(inputStream, outputEntry, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private final static class JarArchive implements Archive<JarEntry> {
        private final JarFile jarFile;

        public JarArchive(JarFile jarFile) {
            this.jarFile = jarFile;
        }

        @Override
        public void copyMetadata(JarEntry inputEntry, JarEntry outputEntry) {
            // Preserve some metadata when possible
            outputEntry.setTime(inputEntry.getTime());
            if (inputEntry.getMethod() == JarEntry.STORED) {
                // For "STORED", size/crc must be set up-front; easiest is to switch to "DEFLATED".
                outputEntry.setMethod(JarEntry.DEFLATED);
            }
        }

        @Override
        public Iterable<JarEntry> getEntries() {
            return jarFile.entries()::asIterator;
        }

        @Override
        public InputStream getInputStream(JarEntry entry) throws IOException {
            return jarFile.getInputStream(entry);
        }

        @Override
        public Manifest getManifest() throws IOException {
            return jarFile.getManifest();
        }

        @Override
        public String getName(JarEntry entry) {
            return entry.getName();
        }

        @Override
        public Path getRootPath() {
            return Path.of(jarFile.getName());
        }

        @Override
        public boolean isDirectory(JarEntry entry) {
            return entry.isDirectory();
        }

        @Override
        public JarEntry newEntry(String name) {
            return new JarEntry(name);
        }

        @Override
        public JarWriter newWriter(Path output, Manifest manifest) throws IOException {
            return new JarWriter(new JarOutputStream(Files.newOutputStream(output), manifest));
        }

        private static final class JarWriter implements ArchiveWriter<JarEntry> {
            private final JarOutputStream jarOutputStream;

            public JarWriter(JarOutputStream jarOutputStream) {
                this.jarOutputStream = jarOutputStream;
            }

            @Override
            public void close() throws IOException {
                jarOutputStream.close();
            }

            @Override
            public void putNextEntry(JarEntry outputEntry, InputStream input) throws IOException {
                jarOutputStream.putNextEntry(outputEntry);
                try (final InputStream inputStream = input) {
                    inputStream.transferTo(jarOutputStream);
                }
                jarOutputStream.closeEntry();
            }
        }

    }
}
