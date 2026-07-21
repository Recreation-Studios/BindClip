package dev.recreation_studios.bindclip.patcher;

import dev.recreation_studios.bindclip.config.PatchProperties;
import dev.recreation_studios.bindclip.ui.ProgressUpdater;
import dev.recreation_studios.bindclip.util.CountedInputStream;
import dev.recreation_studios.bindclip.util.CountedOutputStream;
import dev.recreation_studios.bindclip.util.DownloadUtil;
import dev.recreation_studios.bindclip.util.Util;
import dev.recreation_studios.bindclip.util.exception.CancelledException;
import io.sigpipe.jbsdiff.InvalidHeaderException;
import io.sigpipe.jbsdiff.Patch;
import org.apache.commons.compress.compressors.CompressorException;
import org.apache.commons.io.IOUtils;

import java.io.*;
import java.lang.reflect.Method;
import java.net.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.jar.JarFile;

public class ProgramPatcher {
    private static final String VER_FILE_NAME = "patched.ver";

    private final Proxy proxy;

    private final PatchProperties props;
    private final ProgressUpdater progress;

    private final File patcherDir;
    private final File origFile;
    private final File finalFile;

    public ProgramPatcher(PatchProperties props, Proxy proxy, File workDir, ProgressUpdater progress) {
        this.proxy = proxy;

        this.props = props;
        this.progress = progress;

        patcherDir = new File(workDir, "autool");
        origFile = new File(patcherDir, props.getOriginalName());
        finalFile = new File(patcherDir, props.getFinalName());
    }

    public void init() {
        try {
            Files.createDirectories(patcherDir.toPath());
        } catch (IOException ex) {
            throw new RuntimeException(ex);
        }
    }

    public Method getMainMethod() {
        ensureFinalFile();

        progress.changeStatus("Loading Fixed file...");

        try {
            JarFile jf = new JarFile(finalFile);
            String mainClass;
            if (props.getMainClass() != null) {
                mainClass = props.getMainClass();
            } else {
                mainClass = jf.getManifest().getMainAttributes().getValue("Main-Class");
            }

            if (mainClass == null) {
                throw new RuntimeException("A main class could not be selected, please contact the developer.");
            }

            return new URLClassLoader(new URL[]{finalFile.toURI().toURL()}, null)
                    .loadClass(mainClass)
                    .getDeclaredMethod("main", String[].class);
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }

        //return null;
    }

    private void ensureFinalFile() {
        if (checkFinalFile()) {
            writeVerFile();
            return;
        }

        if (shouldDeferToExistingFinalFile()) {
            System.out.println("Existing fixed file was produced by a newer redist; skipping refix.");
            return;
        }

        System.out.println("The final file is not present or has the wrong hash, refixing.");
        patch();
        writeVerFile();
    }

    private boolean shouldDeferToExistingFinalFile() {
        String currentTs = props.getBuildTimestamp();
        if ("true".equalsIgnoreCase(System.getProperty("dev.recreation_studios.bindclip.simulateOldRedist"))) {
            currentTs = "1970-01-01T00:00:00Z";
        }
        if (currentTs == null || !finalFile.isFile()) return false;

        File verFile = new File(patcherDir, VER_FILE_NAME);
        if (!verFile.isFile()) return false;

        try {
            String storedTs = new String(Files.readAllBytes(verFile.toPath())).trim();
            if (storedTs.compareTo(currentTs) <= 0) return false;

            // Stored timestamp is newer — verify patched.jar is at least a valid JAR before deferring
            try (JarFile jf = new JarFile(finalFile)) {
                return true;
            } catch (IOException ex) {
                System.out.println("Existing fixed file appears corrupt, will be fixed.");
                return false;
            }
        } catch (IOException ex) {
            return false;
        }
    }

    private void writeVerFile() {
        String ts = props.getBuildTimestamp();
        if (ts == null) return;
        try {
            Files.write(new File(patcherDir, VER_FILE_NAME).toPath(), ts.getBytes());
        } catch (IOException ex) {
            System.err.println("Warning: could not write " + VER_FILE_NAME + ": " + ex.getMessage());
        }
    }

    private boolean checkFinalFile() {
        if (!finalFile.isFile()) {
            return false;
        }

        progress.changeStatus("Checking final file integrity...");
        progress.setMaxProgress((int)props.getFinalSize());
        return Util.checkFileIntegrity(finalFile, props.getFinalHash(), progress);
    }

    private void ensureOriginalFile() {
        if (!checkOrigFile()) {
            String hash;
            progress.changeStatus("Downloading original file...");
            progress.setMaxProgress((int)props.getOriginalSize());
            try (OutputStream os = new FileOutputStream(origFile)) {
                hash = DownloadUtil.download(props.getOriginalURL(), proxy, progress, os);
            } catch (IOException ex) {
                throw new RuntimeException("Error downloading original file", ex);
            }

            if (!hash.equalsIgnoreCase(props.getOriginalHash())) {
                progress.error("The downloaded original file does not match the expected hash!");
                throw new CancelledException();
            }
        }
    }

    private boolean checkOrigFile() {
        if (!origFile.isFile()) {
            return false;
        }

        progress.changeStatus("Checking original file integrity...");
        progress.setMaxProgress((int)props.getOriginalSize());
        return Util.checkFileIntegrity(origFile, props.getOriginalHash(), progress);
    }

    private void patch() {
        ensureOriginalFile();

        byte[] origContents, patchContents;

        progress.changeStatus("Reading original file...");
        progress.setMaxProgress((int)props.getOriginalSize());
        try (InputStream is = new CountedInputStream(new FileInputStream(origFile), (p) -> progress.setProgress(p.intValue()))) {
            origContents = IOUtils.toByteArray(is);
        } catch (IOException ex) {
            throw new RuntimeException("Error reading original file", ex);
        }

        progress.changeStatus("Reading fixes...");
        progress.setMaxProgress((int)props.getPatchSize());
        try (InputStream is = new CountedInputStream(getClass().getResourceAsStream(props.getPatchResource()), (p) -> progress.setProgress(p.intValue()))) {
            patchContents = IOUtils.toByteArray(is);
        } catch (IOException ex) {
            throw new RuntimeException("Error reading fixes file", ex);
        }

        progress.changeStatus("Fixing original file...");
        progress.setMaxProgress((int)props.getFinalSize());
        MessageDigest digest;
        try (DigestOutputStream os = new DigestOutputStream(new FileOutputStream(finalFile), digest = Util.createSHA1Digest())) {
            CountedOutputStream cos = new CountedOutputStream(os, (p) -> progress.setProgress(p.intValue()));
            Patch.patch(origContents, patchContents, cos);

            String hash = Util.digestToString(digest, 40);
            if (!hash.equalsIgnoreCase(props.getFinalHash())) {
                progress.error("The fixed final file does not match the expected hash!");
                throw new CancelledException();
            }
        } catch (IOException | CompressorException ex) {
            throw new RuntimeException("Error while fixing original file", ex);
        } catch (InvalidHeaderException ex) {
            throw new RuntimeException("The fix was in an invalid format?", ex);
        }
    }
}
