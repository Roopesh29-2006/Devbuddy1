package com.proofix.runner.polyglot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which database a Python, Node or Go app uses and through what, read from its dependency files and imports.
 * {@code name} is "" when only a library was recognised (for example SQLAlchemy without a driver): never a guess.
 * Connection addresses are never read.
 */
public record DatabaseUse(String name, String driver) {

    public static final DatabaseUse NONE = new DatabaseUse("", "");

    private static final String POSTGRES = "PostgreSQL";
    private static final String MYSQL = "MySQL";
    private static final String SQLITE = "SQLite";
    private static final String MONGO = "MongoDB";

    /** Stands for an SQLAlchemy address that starts with sqlite:// in the code; the rest of it is not kept. */
    static final String SQLITE_ADDRESS = "#sqlite-address";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DJANGO_ENGINE = Pattern.compile("django\\.(?:contrib\\.gis\\.)?db\\.backends\\.(\\w+)");
    private static final Pattern PRISMA_PROVIDER = Pattern.compile("(?s)datasource\\s+\\w+\\s*\\{[^}]*?provider\\s*=\\s*\"(\\w+)\"");

    /** {@code deps}: the dependency files' text; {@code code}: import lines and, for Django, the settings files. */
    static DatabaseUse python(String deps, String code, boolean django) {
        String d = deps.toLowerCase(Locale.ROOT);
        Set<String> names = new LinkedHashSet<>();
        Set<String> drivers = new LinkedHashSet<>();
        pythonDriver(d, code, "psycopg2", POSTGRES, names, drivers);
        pythonDriver(d, code, "psycopg", POSTGRES, names, drivers);
        pythonDriver(d, code, "asyncpg", POSTGRES, names, drivers);
        pythonDriver(d, code, "pymysql", MYSQL, names, drivers);
        pythonDriver(d, code, "mysqlclient", MYSQL, names, drivers);
        if (django) {
            Set<String> engines = new LinkedHashSet<>();
            Matcher m = DJANGO_ENGINE.matcher(code);
            while (m.find()) {
                String e = m.group(1);
                if (e.startsWith("postg")) engines.add(POSTGRES);
                else if (e.equals("mysql")) engines.add(MYSQL);
                else if (e.equals("sqlite3")) engines.add(SQLITE);
            }
            if (!engines.isEmpty()) names = engines; // the settings say more than the installed drivers
            return names.isEmpty() ? NONE : new DatabaseUse(join(names), "Django ORM");
        }
        if (code.contains("import sqlite3") && names.isEmpty()) {
            names.add(SQLITE);
            drivers.add("sqlite3");
        }
        if (code.contains(SQLITE_ADDRESS)) names.add(SQLITE); // also beside another one: many apps use SQLite on a laptop
        if (hasWord(d, "sqlalchemy") || hasWord(d, "flask-sqlalchemy") || imports(code, "sqlalchemy") || imports(code, "flask_sqlalchemy")) {
            drivers.add("SQLAlchemy");
        }
        return new DatabaseUse(join(names), String.join(", ", drivers));
    }

    static DatabaseUse node(String packageJson, String prismaSchema) {
        Set<String> names = new LinkedHashSet<>();
        Set<String> drivers = new LinkedHashSet<>();
        try {
            JsonNode root = JSON.readTree(packageJson);
            dep(root, "pg", POSTGRES, "pg", names, drivers);
            dep(root, "postgres", POSTGRES, "postgres", names, drivers);
            dep(root, "mysql2", MYSQL, "mysql2", names, drivers);
            dep(root, "better-sqlite3", SQLITE, "better-sqlite3", names, drivers);
            dep(root, "sqlite3", SQLITE, "sqlite3", names, drivers);
            dep(root, "mongodb", MONGO, "mongodb", names, drivers);
            dep(root, "mongoose", MONGO, "Mongoose", names, drivers);
            dep(root, "sequelize", null, "Sequelize", names, drivers);
            dep(root, "typeorm", null, "TypeORM", names, drivers);
            if (dep(root, "@prisma/client", null, "Prisma", names, drivers)) {
                Matcher m = PRISMA_PROVIDER.matcher(prismaSchema);
                if (m.find()) {
                    switch (m.group(1)) {
                        case "postgresql", "postgres" -> names.add(POSTGRES);
                        case "mysql" -> names.add(MYSQL);
                        case "sqlite" -> names.add(SQLITE);
                        case "mongodb" -> names.add(MONGO);
                        default -> { }
                    }
                }
            }
        } catch (IOException e) {
            return NONE;
        }
        return new DatabaseUse(join(names), String.join(", ", drivers));
    }

    static DatabaseUse go(String goMod) {
        Set<String> names = new LinkedHashSet<>();
        Set<String> drivers = new LinkedHashSet<>();
        module(goMod, "github.com/jackc/pgx", POSTGRES, "pgx", names, drivers);
        module(goMod, "github.com/lib/pq", POSTGRES, "database/sql (lib/pq)", names, drivers);
        module(goMod, "gorm.io/driver/postgres", POSTGRES, null, names, drivers);
        module(goMod, "github.com/go-sql-driver/mysql", MYSQL, "database/sql (mysql)", names, drivers);
        module(goMod, "gorm.io/driver/mysql", MYSQL, null, names, drivers);
        module(goMod, "github.com/mattn/go-sqlite3", SQLITE, "database/sql (sqlite3)", names, drivers);
        module(goMod, "gorm.io/driver/sqlite", SQLITE, null, names, drivers);
        module(goMod, "gorm.io/gorm", null, "GORM", names, drivers);
        return new DatabaseUse(join(names), String.join(", ", drivers));
    }

    /** "PostgreSQL (psycopg2)", or what is known in plain words. */
    public String plain() {
        if (name.isEmpty() && driver.isEmpty()) return "no database recognised";
        if (name.isEmpty()) return "database not recognised (uses " + driver + ")";
        return driver.isEmpty() ? name : name + " (" + driver + ")";
    }

    /** The code map's kinds for {@code name}. */
    public List<String> datastoreKinds() {
        List<String> out = new ArrayList<>();
        if (name.contains(POSTGRES)) out.add("POSTGRESQL");
        if (name.contains(MYSQL)) out.add("MYSQL");
        if (name.contains(MONGO)) out.add("MONGODB");
        if (name.contains(SQLITE)) out.add("SQLITE");
        return out;
    }

    private static void pythonDriver(String deps, String code, String pkg, String db, Set<String> names, Set<String> drivers) {
        if (hasWord(deps, pkg) || hasWord(deps, pkg + "-binary") || imports(code, pkg)) {
            names.add(db);
            drivers.add(pkg);
        }
    }

    /** A whole package name: "psycopg" does not match "psycopg2" or "psycopg-pool". */
    private static boolean hasWord(String text, String word) {
        return Pattern.compile("(?<![\\w.-])" + Pattern.quote(word) + "(?![\\w.-])").matcher(text).find();
    }

    private static boolean imports(String code, String module) {
        return Pattern.compile("(?m)^\\s*(?:import|from)\\s+" + Pattern.quote(module) + "\\b").matcher(code).find();
    }

    private static boolean dep(JsonNode root, String pkg, String db, String label, Set<String> names, Set<String> drivers) {
        if (root == null || !root.path("dependencies").has(pkg)) return false;
        if (db != null) names.add(db);
        drivers.add(label);
        return true;
    }

    private static void module(String goMod, String module, String db, String label, Set<String> names, Set<String> drivers) {
        if (!goMod.contains(module)) return;
        if (db != null) names.add(db);
        if (label != null) drivers.add(label);
    }

    private static String join(Set<String> names) {
        List<String> out = new ArrayList<>(names);
        if (out.remove(POSTGRES)) out.add(0, POSTGRES);
        return String.join(" or ", out);
    }
}
