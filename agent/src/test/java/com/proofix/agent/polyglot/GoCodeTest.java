package com.proofix.agent.polyglot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the paths and the module list in a Go program say about where it was built. With real Go: {@link GoCodeProofTest}. */
class GoCodeTest {

    private static final String GO = "C:/Program Files/Go/src/runtime/proc.go";
    @TempDir
    Path dir;
    private Path copy;

    @BeforeEach
    void copy() throws Exception {
        copy = dir.resolve("worktrees/repo-1-before");
        Files.createDirectories(copy.resolve("api"));
        Files.createDirectories(copy.resolve("shared"));
        Files.writeString(copy.resolve("api/go.mod"), "module shop/api\n");
        Files.writeString(copy.resolve("shared/go.mod"), "// shared\nmodule shop/shared\n");
    }

    private String in(String file) {
        return copy.resolve(file).toString().replace('\\', '/');
    }

    private GoCode.Seen look(String modules, String... files) {
        byte[] program = ("\1\2 text \0" + String.join("\0", files) + "\0 more \0w\npath\tshop/api\nmod\tshop/api\t(devel)\t\n" + modules + "build\t-compiler=gc\n").getBytes(StandardCharsets.UTF_8);
        return GoCode.look(program, copy, "go run .");
    }

    @Test
    void theCopysCodeGoItselfAndPublishedModulesAreFine() {
        assertNull(look("dep\tgithub.com/x/y\tv1.2.3\th1:abc=\n", in("api/main.go"), GO, "C:/Program Files/Go/src/net/http/server.go", "_cgo_gotypes.go",
                "C:/Users/me/go/pkg/mod/github.com/x/y@v1.2.3/y.go").why());
        assertNull(look("dep\tshop/shared\tv0.0.0\n=>\t../shared\t(devel)\t\n", in("api/main.go"), in("shared/a.go"), GO).why(), "a folder of the same project");
        assertNull(look("dep\tshop/shared\t(devel)\t\n", in("api/main.go"), GO).why(), "a go.work inside the project");
        assertNull(look("dep\ta\tv1.0.0\n=>\tgithub.com/fork/a\tv1.0.1\th1:x=\n", in("api/main.go"), GO).why(), "a published fork");
    }

    @Test
    void codeFromAnotherFolderIsSeen() {
        assertEquals("C:/work/old/lib.go", look("", in("api/main.go"), GO, "C:/work/old/lib.go").from());
        assertEquals("../../prices", look("dep\tprices\tv0.0.0\n=>\t../../prices\t(devel)\t\n", in("api/main.go"), GO).from());
        assertEquals("C:/work/prices", look("dep\tprices\tv0.0.0\n=>\tC:/work/prices\t(devel)\t\n", in("api/main.go"), GO).from());
        assertEquals("prices", look("dep\tprices\t(devel)\t\n", in("api/main.go"), GO).from(), "a go.work outside the project");
        assertTrue(look("", in("api/main.go"), GO, "C:/work/old/lib.go").why().contains("go.mod or go.work points to a folder outside this project"));
    }

    @Test
    void aProgramThatWasBuiltEarlierIsSeen() {
        assertTrue(look("", "C:/work/shop/main.go", GO).why().contains("wasn't built from its own code"));
        assertTrue(look("", in("api/main.go").replace("repo-1-before", "repo-1-before-2"), GO).why().contains("wasn't built from its own code"));
    }

    @Test
    void withoutPathsItCantBeKnown() {
        assertTrue(look("", "shop/main.go", "runtime/proc.go").why().startsWith("DevBuddy couldn't check"));
        assertTrue(GoCode.look(List.of(), copy, "go run ./cmd/api").why().contains("Use \"go run ./cmd/api\""));
        assertEquals("go run ./cmd/api", GoCode.advice("go run ./cmd/api"));
        assertEquals("go run .", GoCode.advice("./shop.exe"));
    }
}
