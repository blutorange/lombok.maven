package lombok.maven;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsRequest;
import org.codehaus.plexus.languages.java.jpms.ResolvePathsResult;

import static java.util.stream.Collectors.toList;


/**
 * Delombok java source with lombok annotations.
 *
 * @author <a href="mailto:anthony@whitford.com">Anthony Whitford</a>
 * @see <a href="http://projectlombok.org/features/delombok.html">Delombok</a>
 */
@Mojo(name="delombok", defaultPhase=LifecyclePhase.GENERATE_SOURCES, requiresDependencyResolution=ResolutionScope.COMPILE, threadSafe=true)
public class DelombokMojo extends AbstractDelombokMojo {

    /**
     * Location of the lombok annotated source files.
     */
    @Parameter(property="lombok.sourceDirectory", defaultValue="${project.basedir}/src/main/lombok", required=true)
    private File sourceDirectory;

    /**
     * Location of the generated source files.
     */
    @Parameter(property="lombok.outputDirectory", defaultValue="${project.build.directory}/generated-sources/delombok", required=true)
    private File outputDirectory;

    @Override
    protected String getGoalDescription() {
        return "Delombok";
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
        final Set<String> sourcePaths = new HashSet<>(this.project.getCompileSourceRoots());
        if (sourceDirectory != null && sourceDirectory.exists() && sourceDirectory.isDirectory()) {
            sourcePaths.add(sourceDirectory.getAbsolutePath());
        }
        return StringUtils.join(sourcePaths, File.pathSeparatorChar);
    }

    @Override
    protected void addSourceRoot(final String path) {
        project.addCompileSourceRoot(path);
    }

    /**
     * Finds the classpath and modulepath elements for main compilation. Based on the maven compiler plugin,
     * see the method with the same name in
     * <a href="https://github.com/apache/maven-compiler-plugin/blob/9290cb337f199673e02b6beac0fba37d8066d72c/src/main/java/org/apache/maven/plugin/compiler/CompilerMojo.java#L257">CompilerMojo</a>
     *
     * <p>Omits some logic needed only for Java version less than 11, such as using DefaultJavaToolChain to get the JDK
     * home for old Java version.
     *
     * <p>There are some circumstances where the maven compiler mojo sets some additional flags (when the current project
     * is a multirelease jar for example). Delombok does not accept these flags, so they are not included here. To support
     * these scenarios, we first need to find a way to pass these flags to delombok.
     * @throws MojoExecutionException if an error occurs while preparing the paths.
     */
    @Override
    protected void preparePaths() throws MojoExecutionException {
        try {
            final Path moduleDeclaration = getModuleInfo();

            if (moduleDeclaration != null) {
                final List<File> dependencyArtifacts = getCompileClasspathElements(project);

                final ResolvePathsRequest<File> request = ResolvePathsRequest.ofFiles(dependencyArtifacts)
                        .setIncludeStatic(true)
                        .setMainModuleDescriptor(moduleDeclaration.toFile());

                final ResolvePathsResult<File> resolvePathsResult = locationManager.resolvePaths(request);

                for (final Map.Entry<File, Exception> pathException : resolvePathsResult.getPathExceptions().entrySet()) {
                    Throwable cause = pathException.getValue();
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    final String fileName = pathException.getKey().getName();
                    getLog().warn("Can't extract module name from " + fileName + ": " + cause.getMessage());
                }

                classpathElements = new ArrayList<>(resolvePathsResult.getClasspathElements().size());
                modulepathElements = new ArrayList<>(resolvePathsResult.getModulepathElements().size());
                for (final File file : resolvePathsResult.getClasspathElements()) {
                    classpathElements.add(file.toPath());
                }
                for (final File file : resolvePathsResult.getModulepathElements().keySet()) {
                    modulepathElements.add(file.toPath());
                }
            } else {
                final List<File> classpathElementFiles = getCompileClasspathElements(project);
                classpathElements = new ArrayList<>(classpathElementFiles.size());
                for (final File file : classpathElementFiles) {
                    classpathElements.add(file.toPath());
                }
                modulepathElements = new ArrayList<>();
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to resolve module paths", e);
        }
    }

    protected final Path getModuleInfo() {
        for (final String root : project.getCompileSourceRoots()) {
            final Path moduleInfoPath = Path.of(root, "module-info.java");
            if (moduleInfoPath.toFile().exists()) {
                return moduleInfoPath.toAbsolutePath();
            }
        }
        return null;
    }

    private List<File> getCompileClasspathElements(MavenProject project) {
        // 3 is outputFolder + 2 preserved for multirelease
        final List<File> list = new ArrayList<>(project.getArtifacts().size() + 3);

        list.add(new File(project.getBuild().getOutputDirectory()));

        for (final Artifact artifact : project.getArtifacts()) {
            if (artifact.getArtifactHandler().isAddedToClasspath()) {
                list.add(artifact.getFile());
            }
        }

        return list;
    }
}
