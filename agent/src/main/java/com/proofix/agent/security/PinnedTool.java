package com.proofix.agent.security;

import com.proofix.runner.angio.AngioPaths;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * [SEC] A scanner program of one exact version. It runs only after {@link #installed} accepts it: a regular file with the
 * pinned SHA-256. {@code tools/security/fetch-scanners.ps1} downloads it; {@code <name>.properties} there has the same values.
 */
record PinnedTool(String name, String version, String sha256) {

    static final String FETCH = "powershell -ExecutionPolicy Bypass -File tools\\security\\fetch-scanners.ps1";

    /** Where the download script puts the program. */
    Path exe(AngioPaths paths) {
        return paths.root().resolve("tools").resolve(name).resolve(version).resolve(name + ".exe");
    }

    /** The installed program, verified. */
    Path installed(AngioPaths paths) throws ScanException {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            throw new ScanException(name + " runs on Windows only for now");
        }
        Path exe = exe(paths);
        verify(exe);
        return exe;
    }

    void verify(Path exe) throws ScanException {
        if (!Files.isRegularFile(exe, LinkOption.NOFOLLOW_LINKS)) {
            throw new ScanException(name + " " + version + " is not installed. From the DevBuddy source folder, run: " + FETCH);
        }
        try (InputStream in = Files.newInputStream(exe, LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            if (!HexFormat.of().formatHex(md.digest()).equals(sha256)) {
                throw new ScanException("refused: " + name + ".exe does not have the pinned SHA-256; delete it and download it again");
            }
        } catch (IOException e) {
            throw new ScanException(name + ".exe could not be read");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
