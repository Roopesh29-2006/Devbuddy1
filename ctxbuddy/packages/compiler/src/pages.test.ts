import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { ContextCompiler } from "./compiler.js";

const made: string[] = [];
after(() => Promise.all(made.map((dir) => fs.rm(dir, { recursive: true, force: true }))));

async function repo(files: Record<string, string>): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-pages-"));
  made.push(dir);
  for (const [f, text] of Object.entries(files)) {
    await fs.mkdir(path.dirname(path.join(dir, f)), { recursive: true });
    await fs.writeFile(path.join(dir, f), text);
  }
  return dir;
}

const pagesOf = async (dir: string) =>
  (await new ContextCompiler().listPages(dir)).map((p) => `${p.method} ${p.path}`);

test("pages are listed for Express with a mounted router, FastAPI, Flask and Spring", async () => {
  const node = await repo({
    "server.js": `const app = require("express")();\nconst orders = require("./routes/orders");\napp.use("/api/orders", orders);\napp.get("/health", (req, res) => res.json({}));\n`,
    "routes/orders.js": `const router = require("express").Router();\nrouter.get("/:id", async (req, res) => {\n  res.json({});\n});\nrouter.post("/new", async (req, res) => {\n  res.json({});\n});\nmodule.exports = router;\n`,
    "client.js": `async function load() {\n  return axios.get("/api/other");\n}\n`,
  });
  assert.deepEqual(await pagesOf(node), ["GET /api/orders/:id", "POST /api/orders/new", "GET /health"]);

  const py = await repo({
    "main.py": `app = FastAPI()\n\n@app.get("/items")\nasync def items():\n    return []\n\n@app.route("/buy", methods=["POST"])\ndef buy():\n    return 1\n`,
  });
  assert.deepEqual(await pagesOf(py), ["POST /buy", "GET /items"]);

  const java = await repo({
    "src/main/java/q/OrderController.java": `package q;\n@RestController\n@RequestMapping("/orders")\nclass OrderController {\n  @GetMapping("/{id}")\n  Object one(@PathVariable long id) {\n    return null;\n  }\n}\n`,
  });
  assert.deepEqual(await pagesOf(java), ["GET /orders/{id}"]);
});

test("a call that waits inside a loop is found through the functions a page calls", async () => {
  const dir = await repo({
    "server.js": `const { listOrders } = require("./orders");\napp.get("/api/orders/:id", async (req, res) => {\n  const names = new Map();\n  for (const n of [1]) names.get(n);\n  res.json(await listOrders());\n});\napp.get("/fast", async (req, res) => {\n  res.json(await listAll());\n});\n`,
    "orders.js": `async function listOrders() {\n  const orders = await db.findOrders();\n  for (const o of orders) {\n    o.items = await db.findItems(o.id);\n  }\n  return Promise.all(orders.map(async (o) => ({ ...o, user: await loadUser(o) })));\n}\nmodule.exports = { listOrders };\n`,
  });
  const c = new ContextCompiler();
  const calls = await c.findLoopedCalls(dir, "get", "/api/orders/7");
  assert.deepEqual(calls.map((x) => `${x.filePath}:${x.line} ${x.call}`), ["orders.js:4 db.findItems", "orders.js:6 loadUser"]);
  assert.deepEqual(await c.findLoopedCalls(dir, "GET", "/fast"), []);

  const py = await repo({
    "main.py": `@app.get("/items")\ndef items(db):\n    rows = db.query("a")\n    return [db.fetch_one(r) for r in rows]\n`,
  });
  assert.deepEqual((await c.findLoopedCalls(py, "GET", "/items")).map((x) => x.call), ["db.fetch_one"]);
});

test("each page is listed with the checks in front of it: its own, its router's and its mount's", async () => {
  const guards = async (dir: string) =>
    Object.fromEntries((await new ContextCompiler().listGuardedPages(dir)).map((p) => [`${p.method} ${p.path}`, p.guards]));
  const node = await repo({
    "server.js": `const app = express();\napp.use(express.json());\napp.get("/open", (req, res) => res.json({}));\napp.use("/orders", require("./orders"));\napp.use("/admin", requireRole("admin"), adminRouter);\n`,
    "orders.js": `const router = express.Router();\nrouter.get("/public", (req, res) => {\n  res.json({});\n});\nrouter.use(requireLogin);\nrouter.get("/:id", [audit, isOwner], (req, res) => {\n  res.json({});\n});\n`,
  });
  assert.deepEqual(await guards(node), {
    "GET /open": [],
    "GET /orders/public": [],
    "GET /orders/:id": ["requireLogin", "audit", "isOwner"],
  });

  const py = await repo({
    "main.py": `router = APIRouter(dependencies=[Depends(signed_in)])\n\n@router.get("/items")\nasync def items(user=Depends(get_current_user)):\n    return []\n\n@app.route("/buy", methods=["POST"])\n@login_required\ndef buy():\n    return 1\n`,
  });
  assert.deepEqual(await guards(py), { "GET /items": ["signed_in", "get_current_user"], "POST /buy": ["login_required"] });
});
