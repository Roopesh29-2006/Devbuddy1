package com.proofix.agent.polyglot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Only https:// and SSH addresses reach git. */
class GitCloneServiceTest {

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"https://github.com/org/repo.git", "HTTPS://example.com/repo", "git@github.com:org/repo.git",
            "ssh://git@example.com/org/repo.git", "ssh://git@example.com:2222/org/repo.git", "https://example.com/@scope/repo"})
    void httpsAndSshAreAccepted(String url) {
        assertTrue(GitCloneService.isGitUrl(url));
        assertNull(GitCloneService.refusal(url));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.com/repo.git", "HTTP://example.com/repo.git", "git://example.com/repo.git",
            "file:///srv/repo.git", "ftp://example.com/repo.git", "ext::sh -c whoami"})
    void everythingElseIsRefusedBeforeGitRuns(String url) {
        assertFalse(GitCloneService.isGitUrl(url));
        List<String> progress = new ArrayList<>();
        Path clones = dir.resolve("clones");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new GitCloneService(clones).cloneOrOpen(url, progress::add));
        assertTrue(e.getMessage().startsWith("Only https:// and SSH addresses"), e.getMessage());
        assertEquals(List.of(), progress);
        assertFalse(Files.exists(clones));
    }

    @Test
    void aFolderIsAFolderAndAnOptionIsNeverAnAddress() {
        for (String s : List.of("C:\\projects\\my-app", "C:/projects/my-app", "/tmp/my-app", "./my-app")) {
            assertFalse(GitCloneService.isGitUrl(s));
            assertNull(GitCloneService.refusal(s));
        }
        assertFalse(GitCloneService.isGitUrl("-u@example.com:org/repo"));
    }
}
