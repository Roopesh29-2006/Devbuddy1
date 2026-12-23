package com.proofix.runner.config;

import com.proofix.runner.detect.MarkerReader;
import com.proofix.runner.detect.StackDetector;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.scan.Limits;
import com.proofix.runner.scan.Scanner;
import com.proofix.runner.scan.model.ScanResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Apps without Java get their database on the code map from the driver they use; Java apps are not touched. */
class OtherStackDatabaseTest {

    @TempDir
    Path dir;

    private List<String> stores() throws Exception {
        ScanResult scan = Scanner.forRepo(Limits.DEFAULTS).scan(dir);
        GraphModel g = ConfigFactsExtractor.extract(scan, new StackDetector(Limits.DEFAULTS.maxMarkerBytes()).detect(scan),
                new MarkerReader(scan.root(), Limits.DEFAULTS.maxMarkerBytes())).graph();
        return g.nodes().stream().filter(n -> n.label().equals(GraphModel.DATASTORE)).map(n -> n.key()).toList();
    }

    @Test
    void pythonAndNodeDriversGiveADatabase() throws Exception {
        Files.writeString(dir.resolve("requirements.txt"), "flask\npsycopg2-binary\n");
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\n");
        assertEquals(List.of("Datastore:POSTGRESQL"), stores());
        Files.delete(dir.resolve("requirements.txt"));
        Files.delete(dir.resolve("app.py"));
        Files.writeString(dir.resolve("package.json"), "{\"dependencies\":{\"express\":\"4\",\"pg\":\"8\"}}");
        assertEquals(List.of("Datastore:POSTGRESQL"), stores());
    }

    @Test
    void sqliteBesideAnotherDatabaseIsOnTheMapToo() throws Exception {
        Files.writeString(dir.resolve("requirements.txt"), "flask\npsycopg[binary]\n");
        Files.writeString(dir.resolve("app.py"), "import os\nfrom flask import Flask\nURI = os.environ.get(\"DATABASE_URL\") or \"sqlite:///x.db\"\n");
        assertEquals(java.util.Set.of("Datastore:POSTGRESQL", "Datastore:SQLITE"), java.util.Set.copyOf(stores()));
    }

    @Test
    void sqliteIsOnTheMapOnlyWithoutJava() throws Exception {
        Files.writeString(dir.resolve("requirements.txt"), "flask\nFlask-SQLAlchemy\n");
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\nURI = \"sqlite:///x.db\"\n");
        assertEquals(List.of("Datastore:SQLITE"), stores());
        Files.writeString(dir.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>a</groupId><artifactId>b</artifactId><version>1</version>"
                + "<dependencies><dependency><groupId>org.xerial</groupId><artifactId>sqlite-jdbc</artifactId><version>3.46.0.0</version></dependency></dependencies></project>");
        assertEquals(List.of(), stores(), "a Java app's SQLite driver is still not a database on the map");
    }

    @Test
    void aJavaAppIsReadAsBefore() throws Exception {
        Files.writeString(dir.resolve("requirements.txt"), "flask\npsycopg2-binary\n");
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\n");
        Files.writeString(dir.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>a</groupId><artifactId>b</artifactId><version>1</version></project>");
        assertEquals(List.of(), stores());
    }
}
