package com.proofix.runner.polyglot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PolyglotAnalyzerTest {

    @Test
    void detectsPythonFastApiAndEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("requirements.txt"), "fastapi==0.115.0\nuvicorn==0.30.0\n");
        Files.writeString(dir.resolve("main.py"), """
                from fastapi import FastAPI
                app = FastAPI()

                @app.get("/health")
                def health():
                    return {"ok": True}

                @app.post("/api/items")
                async def create_item():
                    return {"id": 1}
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("python", a.primaryLanguage());
        assertEquals("fastapi", a.primaryFramework());
        assertEquals(8000, a.defaultPort());
        assertEquals("/health", a.healthPath());
        assertTrue(a.startCommandDisplay().contains("uvicorn"));
        assertTrue(a.startCommandDisplay().contains("main:app"));
        assertFalse(a.hasJavaCodeMapSupport());

        List<String> keys = a.endpoints().stream().map(PolyglotEndpoint::display).toList();
        assertTrue(keys.contains("GET /health"));
        assertTrue(keys.contains("POST /api/items"));
    }

    @Test
    void detectsNodeExpressAndEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("package.json"), """
                {
                  "name": "express-svc",
                  "scripts": { "start": "node server.js" },
                  "dependencies": { "express": "^4.19.0" }
                }
                """);
        Files.writeString(dir.resolve("server.js"), """
                const express = require('express');
                const app = express();
                app.get('/ping', (req, res) => res.send('pong'));
                app.post('/users', (req, res) => res.json({}));
                app.listen(4000);
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("javascript", a.primaryLanguage());
        assertEquals("express", a.primaryFramework());
        assertEquals(4000, a.defaultPort());
        assertEquals("/ping", a.healthPath());
        assertEquals("npm start", a.startCommandDisplay());

        List<String> keys = a.endpoints().stream().map(PolyglotEndpoint::display).toList();
        assertTrue(keys.contains("GET /ping"));
        assertTrue(keys.contains("POST /users"));
    }

    @Test
    void detectsNextJsAppRouterEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("package.json"), """
                { "name": "web", "dependencies": { "next": "14.2.0" }, "scripts": { "dev": "next dev" } }
                """);
        Files.writeString(dir.resolve("next.config.mjs"), "export default {};\n");
        Files.writeString(dir.resolve("tsconfig.json"), "{}");
        Path route = dir.resolve("app/api/widgets/route.ts");
        Files.createDirectories(route.getParent());
        Files.writeString(route, """
                export async function GET() { return Response.json([]); }
                export async function POST() { return Response.json({}); }
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("typescript", a.primaryLanguage());
        assertEquals("nextjs", a.primaryFramework());
        assertEquals(3000, a.defaultPort());

        List<String> keys = a.endpoints().stream().map(PolyglotEndpoint::display).toList();
        assertTrue(keys.contains("GET /api/widgets"));
        assertTrue(keys.contains("POST /api/widgets"));
    }

    @Test
    void detectsGoAndEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("go.mod"), "module example.com/svc\n\nrequire github.com/gin-gonic/gin v1.10.0\n");
        Files.writeString(dir.resolve("main.go"), """
                package main
                func main() {
                    r := gin.Default()
                    r.GET("/healthz", healthHandler)
                    r.POST("/events", createEvent)
                    r.Run(":9090")
                }
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("go", a.primaryLanguage());
        assertEquals("gin", a.primaryFramework());
        assertEquals("/healthz", a.healthPath());
        assertEquals("go run .", a.startCommandDisplay());

        List<String> keys = a.endpoints().stream().map(PolyglotEndpoint::display).toList();
        assertTrue(keys.contains("GET /healthz"));
        assertTrue(keys.contains("POST /events"));
    }

    @Test
    void detectsRustActixAndEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Cargo.toml"), """
                [package]
                name = "svc"
                version = "0.1.0"
                [dependencies]
                actix-web = "4"
                """);
        Path src = dir.resolve("src/main.rs");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
                #[get("/status")]
                async fn status() -> &'static str { "ok" }
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("rust", a.primaryLanguage());
        assertEquals("actix-web", a.primaryFramework());
        assertEquals("cargo run", a.startCommandDisplay());
        assertTrue(a.endpoints().stream().anyMatch(e -> e.display().equals("GET /status")));
    }

    @Test
    void detectsJavaSpringBootAndEndpoints(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("pom.xml"), """
                <project><dependencies>
                  <dependency><artifactId>spring-boot-starter-web</artifactId></dependency>
                  <dependency><artifactId>spring-boot-starter-actuator</artifactId></dependency>
                </dependencies></project>
                """);
        Path cfg = dir.resolve("src/main/resources/application.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, "server:\n  port: 8085\n");

        Path ctrl = dir.resolve("src/main/java/com/example/ItemController.java");
        Files.createDirectories(ctrl.getParent());
        Files.writeString(ctrl, """
                package com.example;
                @RequestMapping("/api/v1")
                public class ItemController {
                    @GetMapping("/items")
                    public String list() { return "[]"; }
                    @PostMapping("/items")
                    public String create() { return "{}"; }
                }
                """);

        RepoAnalysis a = PolyglotAnalyzer.analyze(dir);
        assertEquals("java", a.primaryLanguage());
        assertEquals("spring-boot", a.primaryFramework());
        assertEquals(8085, a.defaultPort());
        assertEquals("/actuator/health", a.healthPath());
        assertTrue(a.hasJavaCodeMapSupport());

        List<String> keys = a.endpoints().stream().map(PolyglotEndpoint::display).toList();
        assertTrue(keys.contains("GET /api/v1/items"));
        assertTrue(keys.contains("POST /api/v1/items"));
    }

    @Test
    void prismasFileIsReadOnlyInsideTheApp(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path app = java.nio.file.Files.createDirectories(dir.resolve("app/src/prisma")).getParent().getParent();
        java.nio.file.Files.writeString(app.resolve("src/prisma/schema.prisma"), "inside");
        java.nio.file.Files.writeString(dir.resolve("other.prisma"), "outside");
        org.junit.jupiter.api.Assertions.assertEquals("inside", PolyglotAnalyzer.prismaSchema(app, "{\"prisma\":{\"schema\":\"src/prisma/schema.prisma\"}}"));
        org.junit.jupiter.api.Assertions.assertEquals("", PolyglotAnalyzer.prismaSchema(app, "{\"prisma\":{\"schema\":\"../other.prisma\"}}"));
        org.junit.jupiter.api.Assertions.assertEquals("", PolyglotAnalyzer.prismaSchema(app, "not json"));
    }

    @Test
    void aTemplateOfPackageJsonIsNotTheAppsFolder(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.createDirectories(dir.resolve("install"));
        java.nio.file.Files.createDirectories(dir.resolve("api"));
        java.nio.file.Files.writeString(dir.resolve("package.json"), "{}");
        java.nio.file.Files.writeString(dir.resolve("loader.js"), "");
        java.nio.file.Files.writeString(dir.resolve("api/loader.js"), "");
        for (String f : java.util.List.of("install", "api")) java.nio.file.Files.writeString(dir.resolve(f + "/package.json"), "{\"scripts\":{\"start\":\"node loader.js\"}}");
        org.junit.jupiter.api.Assertions.assertEquals(".", PolyglotAnalyzer.nodeHome(dir, stack("install")).path());
        org.junit.jupiter.api.Assertions.assertEquals("api", PolyglotAnalyzer.nodeHome(dir, stack("api")).path());
    }

    private static com.proofix.runner.detect.model.Stack stack(String path) {
        return new com.proofix.runner.detect.model.Stack("node@" + path, "node", path, "backend", null, java.util.List.of(), null);
    }

    /** One number of pages everywhere: GET and POST of one path are one page, and none found in the code isn't "0 pages". */
    @Test
    void aPathIsOnePageAndNoneFoundIsSaid(@TempDir java.nio.file.Path empty) throws Exception {
        RepoAnalysis a = PolyglotAnalyzer.analyze(empty);
        assertEquals("no pages found in the code yet", a.withPages(java.util.List.of(), RepoAnalysis.FROM_CODE).pagesText());
        java.util.List<PolyglotEndpoint> two = java.util.List.of(new PolyglotEndpoint("GET", "/a", "", 0, "flask", "a"), new PolyglotEndpoint("POST", "/a", "", 0, "flask", "a"));
        assertEquals("1 page (from the running app)", a.withPages(two, RepoAnalysis.FROM_RUNNING_APP).pagesText());
    }
}
