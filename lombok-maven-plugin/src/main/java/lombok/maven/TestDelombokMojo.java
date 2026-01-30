package lombok.maven;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.codehaus.plexus.languages.java.jpms.JavaModuleDescriptor;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsRequest;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsResult;

import static java.util.stream.Collectors.toList;


/**
 * Delombok java test source with lombok annotations.
 *
 * @author <a href="mailto:anthony@whitford.com">Anthony Whitford</a>
 * @see <a href="http://projectlombok.org/features/delombok.html">Delombok</a>
 */
@Mojo(name="testDelombok", defaultPhase=LifecyclePhase.GENERATE_TEST_SOURCES, requiresDependencyResolution=ResolutionScope.TEST, threadSafe=true)
public class TestDelombokMojo extends AbstractDelombokMojo {

    /**
     * Location of the lombok annotated source files.
     */
    @Parameter(property="lombok.testSourceDirectory", defaultValue="${project.basedir}/src/test/lombok", required=true)
    private File sourceDirectory;

    /**
     * Location of the generated source files.
     */
    @Parameter(property="lombok.testOutputDirectory", defaultValue="${project.build.directory}/generated-test-sources/delombok", required=true)
    private File outputDirectory;

    @Parameter(defaultValue = "${project.testClasspathElements}", readonly = true)
    private List<String> testPath;

    @Override
    protected String getGoalDescription() {
        return "Test Delombok";
    }

    @Override
    protected File getOutputDirectory() {
        return outputDirectory;
    }

    @Override
    protected File getSourceDirectory() {
        return sourceDirectory;
    }

    @Override
    protected String getSourcePath() {
        final Set<String> sourcePaths = new HashSet<>();
        sourcePaths.addAll(project.getCompileSourceRoots());
        sourcePaths.addAll(project.getTestCompileSourceRoots());
        if (sourceDirectory != null && sourceDirectory.exists() && sourceDirectory.isDirectory()) {
            sourcePaths.add(sourceDirectory.getAbsolutePath());
        }
        return StringUtils.join(sourcePaths, File.pathSeparatorChar);
    }

    @Override
    protected void addSourceRoot(final String path) {
        project.addTestCompileSourceRoot(path);
    }

    /**
     * Finds the classpath and modulepath elements for test compilation. Based on the maven compiler plugin,
     * see the method with the same name in
     * <a href="https://github.com/apache/maven-compiler-plugin/blob/9290cb337f199673e02b6beac0fba37d8066d72c/src/main/java/org/apache/maven/plugin/compiler/TestCompilerMojo.java#L235">TestCompilerMojo</a>
     *
     * <p>Omits some logic needed only for Java version less than 11, such as using DefaultJavaToolChain to get the JDK
     * home for old Java version.
     *
     * <p>There are some circumstances where the maven compiler mojo sets some additional flags (e.g. patch-module when
     * the main and test sources both have a module-info.java with the same module name). Delombok does not accept these
     * flags, so they are not included here. To support these scenarios, we first need to find a way to pass these flags
     * to delombok.
     * @throws MojoExecutionException if an error occurs while preparing the paths.
     */
    @Override
    protected void preparePaths() throws MojoExecutionException {
        final Path mainOutputDirectory = Path.of(project.getBuild().getOutputDirectory());

        final Path mainModuleDescriptorClassFile = getBinaryMainModuleInfo();
        JavaModuleDescriptor mainModuleDescriptor = null;

        final Path testModuleDescriptorJavaFile = getSourceTestModuleInfo();
        JavaModuleDescriptor testModuleDescriptor = null;


        // Get additional information from the main module descriptor, if available
        if (mainModuleDescriptorClassFile != null) {
            ResolvePathsResult<String> result;

            try {
               final ResolvePathsRequest<String> request = ResolvePathsRequest.ofStrings(testPath)
                        .setIncludeStatic(true)
                        .setMainModuleDescriptor(mainModuleDescriptorClassFile.toString());

                result = locationManager.resolvePaths(request);

                for (final Map.Entry<String, Exception> pathException : result.getPathExceptions().entrySet()) {
                    Throwable cause = pathException.getValue();
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    String fileName =
                            Paths.get(pathException.getKey()).getFileName().toString();
                    getLog().warn("Can't extract module name from " + fileName + ": " + cause.getMessage());
                }
            } catch (IOException e) {
                throw new MojoExecutionException("Can't extract module name from " + mainModuleDescriptorClassFile + ": " + e.getMessage(), e);
            }

            mainModuleDescriptor = result.getMainModuleDescriptor();

            classpathElements = new ArrayList<>(result.getClasspathElements().size());
            modulepathElements = new ArrayList<>(result.getModulepathElements().size());
            for (final String file : result.getClasspathElements()) {
                classpathElements.add(Path.of(file));
            }
            for (final String file : result.getModulepathElements().keySet()) {
                modulepathElements.add(Path.of(file));
            }
        }

        // Get additional information from the test module descriptor, if available
        if (testModuleDescriptorJavaFile != null) {
            ResolvePathsResult<String> result;

            try {
                ResolvePathsRequest<String> request = ResolvePathsRequest.ofStrings(testPath)
                        .setMainModuleDescriptor(testModuleDescriptorJavaFile.toString());

                result = locationManager.resolvePaths(request);
            } catch (IOException e) {
                throw new MojoExecutionException("Can't extract module name from " + testModuleDescriptorJavaFile + ": " + e.getMessage(), e);
            }

            testModuleDescriptor = result.getMainModuleDescriptor();
        }

        if (testModuleDescriptor != null) {
            modulepathElements = new ArrayList<>();
            for (final String file : testPath) {
                modulepathElements.add(Path.of(file));
            }
            classpathElements = List.of();

            if (mainModuleDescriptor != null) {
                if (getLog().isDebugEnabled()) {
                    getLog().debug("Main and test module descriptors exist:");
                    getLog().debug("  main module = " + mainModuleDescriptor.name());
                    getLog().debug("  test module = " + testModuleDescriptor.name());
                }
            } else {
                // No main binaries available? Means we're a test-only project.
                if (Files.exists(mainOutputDirectory)) {
                    // very odd
                    // Means that main sources must be compiled with -modulesource and -Xmodule:<moduleName>
                    // However, this has a huge impact since you can't simply use it as a classpathEntry
                    // due to extra folder in between
                    throw new MojoExecutionException("Can't compile test sources when main sources are missing a module descriptor");
                }
            }
        } else {
            if (mainModuleDescriptor == null) {
                classpathElements = new ArrayList<>();
                for (final String file : testPath) {
                    classpathElements.add(Path.of(file));
                }
                modulepathElements = Collections.emptyList();
            }
        }
    }

    protected final Path getSourceTestModuleInfo() {
        for (final String root : project.getTestCompileSourceRoots()) {
            final Path moduleInfoPath = Path.of(root).resolve("module-info.java");
            if (moduleInfoPath.toFile().exists()) {
                return moduleInfoPath.toAbsolutePath();
            }
        }
        return null;
    }

    protected final Path getBinaryMainModuleInfo() {
        if (project.getBuild().getOutputDirectory() != null) {
            final Path moduleInfoPath = Path.of(project.getBuild().getOutputDirectory(), "module-info.class");
            if (moduleInfoPath.toFile().exists()) {
                return moduleInfoPath.toAbsolutePath();
            }
        }
        return null;
    }
}
