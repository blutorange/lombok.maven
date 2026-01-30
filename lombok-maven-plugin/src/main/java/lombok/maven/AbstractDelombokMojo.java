package lombok.maven;

import javax.inject.Inject;

import lombok.launch.Delombok;
import org.apache.commons.lang3.JavaVersion;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.languages.java.jpms.LocationManager;
import org.codehaus.plexus.util.FileUtils;
import org.sonatype.plexus.build.incremental.BuildContext;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.Charset;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;

import static java.util.stream.Collectors.joining;

/**
 * Abstract mojo to Delombok java source with lombok annotations.
 *
 * @author <a href="mailto:anthony@whitford.com">Anthony Whitford</a>
 * @see <a href="http://projectlombok.org/features/delombok.html">Delombok</a>
 */
public abstract class AbstractDelombokMojo extends AbstractMojo {
    protected List<Path> classpathElements;
    protected List<Path> modulepathElements;
    private Path tempDirectory;

    /**
     * Add output directory flag.  Adds the output directory to the Maven build path.
     */
    @Parameter(property = "lombok.addOutputDirectory", defaultValue = "true", required = true)
    protected boolean addOutputDirectory;
    /**
     * Build context for improved Maven-Eclipse integration.
     */
    @Inject
    private BuildContext buildContext;
    /**
     * Location manager for finding module infos.
     */
    @Inject
    protected LocationManager locationManager;
    /**
     * Whether to fail on errors during the delombok process, such as Java compilation errors.
     */
    @Parameter(property = "lombok.failOnError", defaultValue = "false", required = true)
    private boolean failOnError;
    /**
     * Encoding.
     */
    @Parameter(property = "lombok.encoding", defaultValue = "${project.build.sourceEncoding}", required = true)
    protected String encoding;
    /**
     * Formatting preferences.
     */
    @Parameter
    protected Map<String, String> formatPreferences;
    /**
     * The plugin dependencies.
     */
    @Parameter(property = "plugin.artifacts", required = true, readonly = true)
    private List<Artifact> pluginArtifacts;
    @Parameter(property = "plugin", required = true, readonly = true)
    protected PluginDescriptor pluginDescriptor;
    /**
     * The Maven project to act upon.
     */
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    protected MavenProject project;
    /**
     * Specifies whether the delombok generation should be skipped.
     */
    @Parameter(property = "lombok.delombok.skip", defaultValue = "false", required = true)
    protected boolean skip;
    /**
     * Verbose flag.  Print the name of each file as it is being delombok-ed.
     */
    @Parameter(property = "lombok.verbose", defaultValue = "false", required = true)
    protected boolean verbose;

    /**
     * The {@code -release} argument for the Java compiler, supported since Java9
     *
     * @see <a href="https://docs.oracle.com/en/java/javase/17/docs/specs/man/javac.html#option-release">javac -release</a>
     * @since 3.6
     */
    @Parameter(property = "maven.compiler.release")
    protected String release;

    @Override
    public final void execute() throws MojoExecutionException {
        try {
            doExecute();
        } finally {
            if (this.tempDirectory != null) {
                try {
                    FileUtils.deleteDirectory(this.tempDirectory.toFile());
                } catch (final IOException e) {
                    getLog().warn("Failed to clean up temporary directory: " + this.tempDirectory, e);
                }
            }
        }
    }

    private void doExecute() throws MojoExecutionException {
        final Log logger = getLog();
        assert null != logger;

        final String goal = getGoalDescription();
        logger.debug("Starting " + goal);
        final File outputDirectory = getOutputDirectory();
        logger.debug("outputDirectory: " + outputDirectory);
        final File sourceDirectory = getSourceDirectory();
        logger.debug("sourceDirectory: " + sourceDirectory);
        final String sourcePath = getSourcePath();
        logger.debug("sourcePath: " + sourcePath);

        if (this.skip) {
            logger.info("Skipping " + goal);
        } else if (sourceDirectory != null && sourceDirectory.exists()) {
            // Build a classPath and modulePath for delombok...
            preparePaths();
            final List<Path> classPathBuilder = new ArrayList<>(classpathElements);
            final List<Path> modulePathBuilder = new ArrayList<>(modulepathElements);
            for (final Artifact artifact : pluginArtifacts) {
                if (artifact.getFile() != null) {
                    classPathBuilder.add(artifact.getFile().toPath());
                }
            }
            // delombok needs tools.jar (prior to Java 9)...
            if (!SystemUtils.isJavaVersionAtLeast(JavaVersion.JAVA_9)) {
                final String javaHome = System.getProperty("java.home");
                final File toolsJar = new File(javaHome,
                        ".." + File.separatorChar + "lib" + File.separatorChar + "tools.jar");
                if (toolsJar.exists()) {
                    try {
                        pluginDescriptor.getClassRealm().addURL(toolsJar.toURI().toURL());
                    } catch (final IOException e) {
                        logger.warn("Unable to add tools.jar; " + toolsJar);
                    }
                } else {
                    logger.warn("Unable to detect tools.jar; java.home is " + javaHome);
                }
            }
            resolveMultiRelease(classPathBuilder);
            resolveMultiRelease(modulePathBuilder);
            if (logger.isDebugEnabled()) {
                logger.debug("classpath:");
                for (final Path path : classPathBuilder) {
                    logger.debug("  " + path);
                }
                logger.debug("modulepath:");
                for (final Path path : modulePathBuilder) {
                    logger.debug("  " + path);
                }
            }
            final String classPath = classPathBuilder.stream().map(Path::toString).collect(joining(File.pathSeparator));
            final String modulePath = modulePathBuilder.stream().map(Path::toString).collect(joining(File.pathSeparator));
            try {
                final Delombok delombok = new Delombok();
                delombok.setVerbose(this.verbose);
                delombok.setClasspath(classPath);
                delombok.setModulepath(modulePath);

                if (StringUtils.isNotBlank(this.encoding)) {
                    try {
                        delombok.setCharset(this.encoding);
                    } catch (final UnsupportedCharsetException e) {
                        logger.error("The encoding parameter is invalid; Please check!", e);
                        throw new MojoExecutionException("Unknown charset: " + this.encoding, e);
                    }
                } else {
                    logger.warn("No encoding specified; using default: " + Charset.defaultCharset());
                }

                if (null != formatPreferences && !formatPreferences.isEmpty()) {
                    try {
                        // Construct a list array just like the command-line option...
                        final List<String> formatOptions = new ArrayList<>(formatPreferences.size());
                        for (final Map.Entry<String, String> entry : formatPreferences.entrySet()) {
                            final String key = entry.getKey();
                            // "pretty" is an exception -- it has no value...
                            formatOptions.add("pretty".equalsIgnoreCase(key) ? key : (key + ':' + entry.getValue()));
                        }
                        delombok.setFormatPreferences(delombok.formatOptionsToMap(formatOptions));
                    } catch (final Exception e) {
                        logger.error("The formatPreferences parameter is invalid; Please check!", e);
                        throw new MojoExecutionException("Invalid formatPreferences: " + this.formatPreferences, e);
                    }
                }

                try {
                    delombok.setOutput(outputDirectory);
                    delombok.setSourcepath(getSourcePath());
                    delombok.addDirectory(sourceDirectory);
                    if (buildContext.hasDelta(sourceDirectory)) {
                        // Workaround since lombok.delombok.Delombok does not return error status properly
                        // It checks for compiler errors at a very early stage. But that misses out on
                        // many errors that only occur later, such as module that cannot be found or methods that
                        // do not exist. If enabled, fail if the Java compiler prints any errors to stderr.
                        final PrintStream originalErr = System.err;
                        final CapturingPrintStream capturingPrintStream = CapturingPrintStream.create();
                        final boolean delombokSuccess;
                        try {
                            System.setErr(capturingPrintStream);
                            delombokSuccess = delombok.delombok();
                        } finally {
                            System.setErr(originalErr);
                        }
                        final String errorOutput = capturingPrintStream.getCapturedOutput();
                        System.err.print(errorOutput);
                        final boolean success = delombokSuccess && !errorOutput.contains("error:");
                        if (failOnError && !success) {
                            throw new MojoExecutionException(goal + " failed; See log for details.");
                        }
                        logger.info(goal + " complete.");

                        if (this.addOutputDirectory) {
                            // adding generated sources to Maven project
                            addSourceRoot(outputDirectory.getCanonicalPath());
                            // Notify build context about a file created, updated or deleted...
                            buildContext.refresh(outputDirectory);
                        }
                    } else {
                        logger.info(goal + " skipped; No deltas detected.");
                    }
                } catch (final IOException e) {
                    logger.error("Unable to delombok!", e);
                    throw new MojoExecutionException("I/O problem during delombok", e);
                }
            } catch (final ClassNotFoundException | IllegalAccessException | InvocationTargetException |
                           InstantiationException | NoSuchMethodException e) {
                throw new MojoExecutionException("Unable to delombok", e);
            }
        } else {
            logger.warn("Skipping " + goal + "; no source to process.");
        }
    }

    protected abstract void addSourceRoot(String path);

    protected abstract String getGoalDescription();

    protected abstract File getOutputDirectory();

    protected abstract File getSourceDirectory();

    protected abstract String getSourcePath();

    /**
     * Analyze the environment and determines the classpath and modulepath elements. Must set the
     * {@link #classpathElements} and {@link #modulepathElements} fields.
     *
     * @throws MojoExecutionException if an error occurs while preparing the paths.
     */
    protected abstract void preparePaths() throws MojoExecutionException;

    /**
     * For each  multi-release jar in the given path elements, flattens it to a temporary JAR file. That is, copies
     * the content of META-INF/versions/<v>/ entries for all v &lt;= target version over the base entries.
     *
     * <p>Needed due to delombok bug
     * <a href="https://github.com/projectlombok/lombok/issues/3389">projectlombok/lombok#3389</a>
     * @param pathElements The path elements to process; modified in place
     * @throws MojoExecutionException If an error occurs while processing a multi-release jar
     */
    private void resolveMultiRelease(List<Path> pathElements) throws MojoExecutionException {
        final ListIterator<Path> iterator = pathElements.listIterator(0);
        final Path tempDir;
        try {
            tempDir= getTemporaryDir();
        } catch (final IOException e) {
            throw new MojoExecutionException("Unable to create temporary directory for multi-release jar processing", e);
        }
        while (iterator.hasNext()) {
            final Path input = iterator.next();
            try {
                final Path processed = MultiReleaseHelper.flattenIfMultiRelease(getLog(), input, release, tempDir);
                iterator.set(processed);
            } catch (final IOException e) {
                throw new MojoExecutionException("Unable to process multi-release jar: " + input, e);
            }
        }
    }

    private Path getTemporaryDir() throws IOException {
        if (this.tempDirectory == null) {
            final Path targetDir = Path.of(project.getBuild().getDirectory());
            final Path tempBaseDir = targetDir.resolve("lombok-maven-plugin");
            Files.createDirectories(tempBaseDir);
            this.tempDirectory = Files.createTempDirectory(tempBaseDir, "mr-");
        }
        return this.tempDirectory;
    }
}
