import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { ContextCompiler, hasDiskIndex } from "./compiler.js";
import { countTokens } from "./tokenizer.js";

async function withRepo(files: Record<string, string>, run: (dir: string) => Promise<void>) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-symbols-"));
  try {
    for (const [name, text] of Object.entries(files)) {
      await fs.mkdir(path.dirname(path.join(dir, name)), { recursive: true });
      await fs.writeFile(path.join(dir, name), text);
    }
    await run(dir);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
}

const SHOP = {
  "server.js": `const express = require("express");
const { loadItems } = require("./items");
const app = express();

app.get("/api/orders", async (req, res) => {
  const orders = await listOrders();
  for (const order of orders) {
    order.items = await loadItems(order.id);
  }
  res.json(orders);
});

app.get("/health", (req, res) => res.send("ok"));
`,
  "items.js": `/** Items of one order. */
async function loadItems(orderId) {
  return db.query("select * from items where order_id = ?", [orderId]);
}

function formatPrice(cents) {
  return (cents / 100).toFixed(2);
}

module.exports = { loadItems, formatPrice };
`,
};

test("an inline Express handler is a symbol, so a question about its route finds it", async () => {
  await withRepo(SHOP, async (dir) => {
    const result = await new ContextCompiler().compile(dir, { task: "why is GET /api/orders slow" });
    assert.equal(result.items[0].name, "GET /api/orders");
    assert.ok(result.items[0].content.includes("await loadItems(order.id)"));
    assert.ok(result.items.some((i) => i.name === "loadItems"));
    assert.ok(!result.items.some((i) => i.name === "formatPrice" && i.tier === 1));
  });
});

test("reported tokens match the packet that is really sent, and stay in budget", async () => {
  await withRepo(SHOP, async (dir) => {
    for (const tokenBudget of [250, 4000]) {
      const r = await new ContextCompiler().compile(dir, { task: "why is GET /api/orders slow", tokenBudget });
      const real = countTokens(r.formattedPacket);
      assert.ok(Math.abs(real - r.usedTokens) <= 25, `${real} vs ${r.usedTokens}`);
      assert.ok(real <= tokenBudget, `${real} > ${tokenBudget}`);
    }
  });
});

test("excluded symbols are not sent again, and a class is not sent with its own methods", async () => {
  await withRepo(
    { "cart.ts": "export class Cart {\n  items: number[] = [];\n  addItem(n: number) {\n    this.items.push(n);\n  }\n  totalCart() {\n    return this.items.length;\n  }\n}\n" },
    async (dir) => {
      const c = new ContextCompiler();
      const all = await c.compile(dir, { task: "change the Cart class" });
      assert.deepEqual(all.items.filter((i) => i.tier === 1).map((i) => i.name), ["Cart"]);
      assert.equal(all.items.length, 1);
      const rest = await c.compile(dir, { task: "change the Cart class", excludeSymbols: ["Cart"] });
      assert.ok(!rest.items.some((i) => i.name === "Cart"));
    }
  );
});

test("Java: classes, methods, calls and Spring routes are indexed", async () => {
  await withRepo(
    {
      "src/main/java/shop/OrderController.java": `package shop;
import shop.repo.ItemRepository;

@RestController
@RequestMapping("/api")
public class OrderController {
  private final ItemRepository items;

  @GetMapping("/orders")
  public List<Order> list() {
    for (Order o : orders.findAll()) {
      o.setItems(items.findByOrder(o.getId()));
    }
    return all;
  }
}
`,
      "src/main/java/shop/repo/ItemRepository.java": `package shop.repo;
public class ItemRepository {
  public List<Item> findByOrder(long id) { return jdbc.query("..."); }
}
`,
    },
    async (dir) => {
      const c = new ContextCompiler();
      const [list] = await c.findSymbols(dir, "OrderController.list");
      assert.deepEqual(list.definedRoutes, ["/api/orders"]);
      const [find] = await c.findSymbols(dir, "findByOrder");
      const refs = await c.findReferences(dir, find);
      assert.deepEqual(refs.map((r) => [r.from.qualifiedName, r.line]), [["OrderController.list", 12]]);
    }
  );
});

test("outline and references point at the right lines", async () => {
  await withRepo(SHOP, async (dir) => {
    const c = new ContextCompiler();
    const outline = await c.outlineFile(dir, "./items.js");
    assert.deepEqual(outline?.symbols.map((s) => [s.name, s.startLine, s.endLine]), [["loadItems", 2, 4], ["formatPrice", 6, 8]]);
    assert.equal(await c.outlineFile(dir, "missing.js"), null);
    const [target] = await c.findSymbols(dir, "loadItems");
    const refs = await c.findReferences(dir, target);
    assert.deepEqual(refs.map((r) => [r.from.name, r.line]), [["GET /api/orders", 8]]);
  });
});

test("editSymbol replaces and inserts, keeps line endings, and refuses broken code", async () => {
  const source = "/** Adds. */\r\nexport function add(a: number, b: number) {\r\n  return a - b;\r\n}\r\n\r\nexport const two = 2;\r\n";
  await withRepo({ "m.ts": source }, async (dir) => {
    const file = path.join(dir, "m.ts");
    const c = new ContextCompiler();
    const add = async () => (await c.findSymbols(dir, "add"))[0];

    const broken = await c.editSymbol(dir, await add(), "function add( {");
    assert.equal(broken.ok, false);
    assert.equal(await fs.readFile(file, "utf-8"), source);

    const fixed = await c.editSymbol(dir, await add(), "export function add(a: number, b: number) {\n  return a + b;\n}\n");
    assert.deepEqual(fixed, { ok: true, startLine: 2, endLine: 4 });
    assert.equal(await fs.readFile(file, "utf-8"), source.replace("a - b", "a + b"));

    const before = await c.editSymbol(dir, await add(), "const zero = 0;", "before");
    assert.deepEqual(before, { ok: true, startLine: 1, endLine: 1 });
    const after = await c.editSymbol(dir, await add(), "export const one = 1;", "after");
    assert.ok(after.ok);
    const text = await fs.readFile(file, "utf-8");
    assert.ok(text.startsWith("const zero = 0;\r\n\r\n/** Adds. */\r\nexport function add"));
    assert.ok(text.includes("}\r\n\r\nexport const one = 1;\r\n\r\nexport const two"));
    assert.equal(text.split("\r\n")[(after.ok ? after.startLine : 0) - 1], "export const one = 1;");
    assert.ok(!/[^\r]\n/.test(text));
  });
});

test(".gitignore is respected and .ctxignore can bring a path back", async () => {
  await withRepo(
    { ".gitignore": "vendor/\n/gen\n", "vendor/a.js": "function vendored() {}", "gen/b.js": "function generated() {}", "src/gen/c.js": "function kept() {}" },
    async (dir) => {
      const names = async () => (await new ContextCompiler().getGraphSnapshot(dir)).nodes.map((n) => n.name).sort();
      assert.deepEqual(await names(), ["kept"]);
      await fs.writeFile(path.join(dir, ".ctxignore"), "!/gen\n");
      assert.deepEqual(await names(), ["generated", "kept"]);
    }
  );
});

test("the disk index is reused, refreshed for changed files, and ignored when damaged", async () => {
  await withRepo(SHOP, async (dir) => {
    await new ContextCompiler().indexRepo(dir);
    assert.equal(await hasDiskIndex(dir), false);

    await new ContextCompiler({ diskCache: true }).indexRepo(dir);
    assert.equal(await hasDiskIndex(dir), true);
    const warm = new ContextCompiler({ diskCache: true });
    await warm.indexRepo(dir);
    assert.deepEqual([warm.lastIncrementalStats.parsedFiles, warm.lastIncrementalStats.cachedFiles], [0, 2]);

    await fs.appendFile(path.join(dir, "items.js"), "\nfunction added() {\n  return 1;\n}\n");
    const changed = new ContextCompiler({ diskCache: true });
    assert.equal((await changed.findSymbols(dir, "added")).length, 1);
    assert.equal(changed.lastIncrementalStats.cachedFiles >= 1, true);

    await fs.writeFile(path.join(dir, ".ctx-compile", "index.json"), "{broken");
    assert.equal((await new ContextCompiler({ diskCache: true }).findSymbols(dir, "loadItems")).length, 1);
  });
});

test("a rename follows imports, exports, module objects and aliases, and leaves same-named fields alone", async () => {
  const files = {
    ...SHOP,
    "report.js": `const items = require("./items");\n// loadItems is slow\nasync function report(row) {\n  const all = await items.loadItems(1);\n  return { loadItems: all, name: row.loadItems };\n}\nmodule.exports = { report };\n`,
    "view.ts": `import { loadItems as get } from "./items";\nexport { loadItems } from "./items";\nexport const first = () => get(1);\n`,
    "extra.js": `const { loadItems } = require("./items");\nmodule.exports.tools = { loadItems };\n`,
    "src/lib/price.ts": `import { loadItems } from "@/items";\nexport const p = loadItems;\n`,
    "other.js": `function other(loadItems) {\n  return loadItems;\n}\nmodule.exports = { other };\n`,
  };
  await withRepo(files, async (dir) => {
    const c = new ContextCompiler();
    const [target] = await c.findSymbols(dir, "loadItems", "items.js");
    const r = await c.renameSymbol(dir, target, "fetchItems");
    assert.ok(r.ok, r.ok ? "" : r.error);
    const read = (f: string) => fs.readFile(path.join(dir, f), "utf-8");
    assert.match(await read("items.js"), /async function fetchItems\([\s\S]*module\.exports = \{ fetchItems, formatPrice \}/);
    assert.match(await read("server.js"), /const \{ fetchItems \} = [\s\S]*await fetchItems\(order\.id\)/);
    assert.match(await read("report.js"), /items\.fetchItems\(1\);\n  return \{ loadItems: all, name: row\.loadItems \}/);
    assert.match(await read("view.ts"), /import \{ fetchItems as get \} [^\n]*\nexport \{ fetchItems \}/);
    assert.match(await read("extra.js"), /tools = \{ loadItems: fetchItems \}/, "the key other code reads stays");
    assert.match(await read("src/lib/price.ts"), /import \{ fetchItems \} from "@\/items";\nexport const p = fetchItems;/);
    assert.equal(await read("other.js"), files["other.js"]);
    assert.ok(r.notChanged.includes("report.js:2"), "a comment is reported");
    assert.ok(r.notChanged.includes("other.js:1"));
    assert.equal((await c.searchSymbols(dir, "fetchi"))[0].name, "fetchItems");
  });
});

test("a rename writes nothing when a same-named thing makes it unsafe", async () => {
  const refuse = async (extra: Record<string, string>, to: string, why: RegExp, symbol = "loadItems", file = "items.js") =>
    withRepo({ ...SHOP, ...extra }, async (dir) => {
      const c = new ContextCompiler();
      const [target] = await c.findSymbols(dir, symbol, file);
      const r = await c.renameSymbol(dir, target, to);
      assert.ok(!r.ok);
      assert.match(r.error, why);
      assert.equal(await fs.readFile(path.join(dir, "items.js"), "utf-8"), SHOP["items.js"]);
    });
  await refuse({}, "formatPrice", /already used/);
  await refuse({}, "not valid", /not a new valid name/);
  await refuse({ "a.js": `const x = require("./items");\nfunction f(loadItems) {\n  return loadItems + x;\n}\n` }, "get", /a\.js line 2: a parameter/);
  await refuse({ "a.js": `const x = require("./items");\nfunction f() {\n  const loadItems = 1;\n  return loadItems + x;\n}\n` }, "get", /a\.js line 3: another/);
  await refuse({ "a.js": `const x = require("./items");\nfunction loadItems() {\n  return x;\n}\n` }, "get", /a\.js:2 also defines/);
  await refuse({ "a.ts": `import { loadItems } from "#shop/items";\nexport const a = loadItems;\n` }, "get", /a\.ts imports "loadItems" from "#shop\/items"/);
  await refuse({ "s.py": `class Shop:\n    def total(self):\n        return 1\n` }, "sum_all", /not a top-level/, "total", "s.py");
});

test("a Python rename changes imports and module access, not keyword arguments", async () => {
  await withRepo(
    {
      "store.py": "def load(limit):\n    return limit\n",
      "a.py": "from store import load\n\ndef run(x):\n    return x.go(load=load(1))\n",
      "b.py": "import store\n\ndef run(x):\n    return store.load(1) + x.load\n",
    },
    async (dir) => {
      const c = new ContextCompiler();
      const [target] = await c.findSymbols(dir, "load");
      const r = await c.renameSymbol(dir, target, "fetch_rows");
      assert.ok(r.ok, r.ok ? "" : r.error);
      const read = (f: string) => fs.readFile(path.join(dir, f), "utf-8");
      assert.match(await read("a.py"), /import fetch_rows[\s\S]*x\.go\(load=fetch_rows\(1\)\)/);
      assert.match(await read("b.py"), /store\.fetch_rows\(1\) \+ x\.load\n/);
    }
  );
});

test("deleteSymbol removes a symbol with its comment, and refuses while something still uses it", async () => {
  const files = {
    "a.ts": 'import { used } from "./b";\r\n\r\n// Old way.\r\nexport function old() {\r\n  return used();\r\n}\r\n\r\nexport const keep = 1;\r\n',
    "b.ts": "export function used() {\n  return 1;\n}\n\nexport function listed() {\n  return 2;\n}\n",
    "c.ts": 'export { listed } from "./b";\n',
    "d.py": "@app.task\ndef job():\n    return 1\n\n\ndef other():\n    return 2\n",
    "e.ts": "function wrap(f: unknown) { return f; }\n@Dec()\nexport class Page {}\n",
    "f.go": "package f\n\nfunc only() int { return 1 }\n\nfunc caller() int { return only() }\n",
  };
  await withRepo(files, async (dir) => {
    const c = new ContextCompiler();
    const drop = async (name: string) => c.deleteSymbol(dir, (await c.findSymbols(dir, name))[0]);
    const read = (name: string) => fs.readFile(path.join(dir, name), "utf-8");
    const refused = async (name: string, why: RegExp) => {
      const res = await drop(name);
      assert.ok(!res.ok && why.test(res.error), JSON.stringify(res));
    };
    await refused("used", /still used in .*a\.ts:/);
    await refused("listed", /still used in c\.ts:1/);
    await refused("Page", /line 2 above Page may belong to it/);
    await refused("only", /still used in f\.go:5/);
    assert.deepEqual([await read("a.ts"), await read("b.ts"), await read("e.ts")], [files["a.ts"], files["b.ts"], files["e.ts"]]);

    assert.deepEqual(await drop("old"), { ok: true });
    assert.equal(await read("a.ts"), 'import { used } from "./b";\r\n\r\nexport const keep = 1;\r\n');
    assert.deepEqual(await drop("job"), { ok: true });
    assert.equal(await read("d.py"), "\ndef other():\n    return 2\n");
    assert.deepEqual(await drop("caller"), { ok: true });
    assert.deepEqual(await drop("only"), { ok: true });
    assert.equal(await read("f.go"), "package f\n");
  });
});
