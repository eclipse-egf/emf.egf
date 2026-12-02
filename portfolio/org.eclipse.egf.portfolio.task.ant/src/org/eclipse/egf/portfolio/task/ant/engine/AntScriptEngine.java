/**
 * <copyright>
 * 
 * Copyright (c) 2009-2010 Thales Corporate Services S.A.S.
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 * 
 * Contributors:
 * Thales Corporate Services S.A.S - initial API and implementation
 * 
 * </copyright>
 */
package org.eclipse.egf.portfolio.task.ant.engine;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import org.apache.tools.ant.BuildException;
import org.apache.tools.ant.Project;
import org.apache.tools.ant.ProjectHelper;
import org.eclipse.core.runtime.FileLocator;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.SubMonitor;
import org.eclipse.egf.core.platform.uri.TargetPlatformURIConverter;
import org.eclipse.egf.core.producer.InvocationException;
import org.eclipse.egf.ftask.producer.context.ITaskProductionContext;
import org.eclipse.egf.model.fcore.Contract;
import org.eclipse.egf.model.ftask.Task;
import org.eclipse.egf.model.types.Type;
import org.eclipse.egf.model.types.TypeString;
import org.eclipse.egf.portfolio.task.ant.Activator;
import org.eclipse.egf.portfolio.task.ant.Messages;
import org.eclipse.emf.common.util.URI;
import org.eclipse.osgi.util.NLS;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.PluginRegistry;

/**
 * @author xiaoru chen
 * 
 */
public class AntScriptEngine {

    private static final String XML = "xml"; //$NON-NLS-1$
    private static final String DYNAMIC = "dynamic"; //$NON-NLS-1$
    public final static String TASK_PRODUCTION_CONTEXT = "TaskProductionContext"; //$NON-NLS-1$

    public void executeAntTask(Task task, ITaskProductionContext context, SubMonitor monitor) throws Exception {
        String implementation = task.getImplementationValue().trim();

        File antFile = null;
        if (DYNAMIC.equals(implementation.toLowerCase())) {
            antFile = handleDynamicAntFile(context, task);
        } else
            antFile = getFile(implementation);

        if (!antFile.isFile()) {
            throw new IOException("Cannot find Ant script: " + implementation); //$NON-NLS-1$
        }

        // Create a ant project
        AntProject p = new AntProject();
        // Create a default log listeners
        AntTaskBuildLogger consoleLogger = new AntTaskBuildLogger();
        consoleLogger.setErrorPrintStream(System.err);
        consoleLogger.setOutputPrintStream(System.out);
        consoleLogger.setMessageOutputLevel(Project.MSG_INFO);
        p.addBuildListener(consoleLogger);
        try {
            // Execute the ant task.
            SubMonitor subMonitor = ((SubMonitor) monitor).newChild(100, SubMonitor.SUPPRESS_NONE);
            p.fireBuildStarted();
            // Init the project
            p.init();
            ProjectHelper.configureProject(p, antFile);
            // execute some target.
            String defaultTarget = p.getDefaultTarget();
            p.addReference(TASK_PRODUCTION_CONTEXT, context);
            p.executeTarget(defaultTarget);
            p.fireBuildFinished(null);
            doSubMonitor(subMonitor);
        } catch (BuildException be) {
            p.fireBuildFinished(be);
            throw be;
        } finally {
            if (DYNAMIC.equals(implementation.toLowerCase())) 
                antFile.delete();
        }
    }

    protected File handleDynamicAntFile(ITaskProductionContext context, Task task) throws IOException, InvocationException {
        Contract contract = task.getContract(XML);
        if (contract == null)
            throw new IllegalStateException(Messages.AntScriptEngine_2);
        
        Type type = contract.getType();
        if (type == null || !(type instanceof TypeString)) 
            throw new IllegalStateException(Messages.AntScriptEngine_3);
        
        String xml = (String) context.getInputValue(contract.getName(), contract.getType().getType());
        
        if (xml == null)
            throw new IllegalStateException(Messages.AntScriptEngine_4);
        
        File antFile = File.createTempFile("egf", "tempAntFile"); //$NON-NLS-1$ //$NON-NLS-2$
        
        FileWriter fileWriter = new FileWriter(antFile);
        fileWriter.write(xml);
        fileWriter.close();
        
        return antFile;
    }

    private void doSubMonitor(SubMonitor subMonitor) {
        subMonitor.worked(100);
        if (subMonitor.isCanceled()) {
            throw new OperationCanceledException();
        }
    }

    private File getFile(String value) throws IOException {
        URI uri = URI.createURI(value);
        URL script;
        TargetPlatformURIConverter converter = new TargetPlatformURIConverter();
        try {
            script = resolveTarget(converter.normalize(uri));
        } finally {
            converter.dispose();
        }
        if ("file".equals(script.getProtocol())) { //$NON-NLS-1$
            return toPath(script).toFile();
        }
        if ("jar".equals(script.getProtocol())) { //$NON-NLS-1$
            JarURLConnection connection = (JarURLConnection) script.openConnection();
            URL archiveURL = connection.getJarFileURL();
            if ("file".equals(archiveURL.getProtocol())) { //$NON-NLS-1$
                Path archive = toPath(archiveURL).toRealPath();
                return resolveEntry(extractArchive(archive), connection.getEntryName()).toFile();
            }
        }
        throw new IOException("Ant script must be a local file or a local JAR entry: " + value); //$NON-NLS-1$
    }

    private static Path toPath(URL url) throws IOException {
        try {
            return Path.of(url.toURI());
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IOException("Invalid Ant file URL: " + url, e); //$NON-NLS-1$
        }
    }

    private static synchronized Path extractArchive(Path archive) throws IOException {
        Path cache = Platform.getStateLocation(Activator.getDefault().getBundle()).toFile().toPath().resolve("ant-archives"); //$NON-NLS-1$
        String key = archiveKey(archive);
        Path extracted = cache.resolve(key);
        if (Files.isDirectory(extracted)) {
            return extracted;
        }

        Files.createDirectories(cache);
        Path staging = Files.createTempDirectory(cache, "extract-"); //$NON-NLS-1$
        try {
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    Path destination = resolveEntry(staging, entry.getName());
                    if (entry.isDirectory()) {
                        Files.createDirectories(destination);
                    } else {
                        Files.createDirectories(destination.getParent());
                        try (var contents = zip.getInputStream(entry)) {
                            Files.copy(contents, destination);
                        }
                    }
                }
            }
            if (!key.equals(archiveKey(archive))) {
                throw new IOException("Ant archive changed during extraction: " + archive); //$NON-NLS-1$
            }
            return Files.move(staging, extracted, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.walkFileTree(staging, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                        if (failure != null) {
                            throw failure;
                        }
                        Files.delete(directory);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }

    private static String archiveKey(Path archive) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); //$NON-NLS-1$
            digest.update(archive.toUri().toASCIIString().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            try (var input = new DigestInputStream(Files.newInputStream(archive), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path resolveEntry(Path root, String name) throws IOException {
        try {
            if (name != null && !name.isEmpty() && !name.contains("\\") && !name.contains(":")) { //$NON-NLS-1$ //$NON-NLS-2$
                Path relative = Path.of(name);
                Path resolved = root.resolve(relative).normalize();
                if (!relative.isAbsolute() && resolved.startsWith(root) && !resolved.equals(root)) {
                    return resolved;
                }
            }
        } catch (InvalidPathException e) {
            throw new IOException("Invalid Ant archive entry: " + name, e); //$NON-NLS-1$
        }
        throw new IOException("Invalid Ant archive entry: " + name); //$NON-NLS-1$
    }

    /**
     * @see org.eclipse.egf.core.platform.uri.TargetPlatformURIHandlerImpl#resolveTarget()
     */
    public static URL resolveTarget(URI uri) throws IOException {
        if (uri.isPlatform() == false) {
            return new URL(uri.toString());
        }
        String pluginID = uri.segment(1);
        // Retrieve the target bundle (either workspace or target) if any
        IPluginModelBase model = PluginRegistry.findModel(pluginID);
        if (model == null) {
            if (uri.isPlatformPlugin()) {
                return FileLocator.resolve(new URL(uri.toString()));
            }
            throw new IOException(NLS.bind("Unable to resolve target plug-in \"{0}\".", pluginID)); //$NON-NLS-1$                    
        }
        // Not sure if it's needed however we are conservative here
        if (model.isEnabled() == false) {
            throw new IOException(NLS.bind("Target plug-in is disabled \"{0}\".", pluginID)); //$NON-NLS-1$
        }
        IPath path = new org.eclipse.core.runtime.Path(uri.toPlatformString(true)).removeFirstSegments(1);
        File file = new File(model.getInstallLocation());
        if (file.exists() == false) {
            throw new IOException(NLS.bind("Target install location \"{0}\" doesn't exist.", file.toString())); //$NON-NLS-1$
        }
        // regular directory
        if (file.isFile() == false) {
            file = new File(model.getInstallLocation(), path.toOSString());
            if (file.exists() == false) {
                throw new IOException(NLS.bind("Target resource \"{0}\" doesn't exist.", file.toString())); //$NON-NLS-1$
            }
            return file.toURI().toURL();
        }
        // jar or zip file see getInstallLocation() for comments
        // inner jar or zip file are not supported
        String archiveURL = file.toURI().toASCIIString().replace("!", "%21"); //$NON-NLS-1$ //$NON-NLS-2$
        String entry = Arrays.stream(path.segments()).map(segment -> URI.encodeSegment(segment, false)).collect(Collectors.joining("/")); //$NON-NLS-1$
        return new URL("jar:" + archiveURL + "!/" + entry); //$NON-NLS-1$ //$NON-NLS-2$
    }
}
