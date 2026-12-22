import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";
import { AstParser, ContextCompiler, countTokens } from "./index.js";
import { detectLanguage } from "./languages.js";

async function repo(files: Record<string, string>): Promise<string> {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "ctx-lang-"));
  for (const [name, text] of Object.entries(files)) {
    await fs.mkdir(path.dirname(path.join(root, name)), { recursive: true });
    await fs.writeFile(path.join(root, name), text);
  }
  return root;
}

const SAMPLES: Array<{ file: string; source: string; found: string[]; uses: Record<string, string[]> }> = [
  {
    file: "cart.go",
    source: `package shop
import m "example.com/shop/money"

// Total sums.
func Total(items []Item) int { return m.Sum(items) }

type Cart struct { Items []Item }
type Payer interface { Pay(c Cart) error }

func (c *Cart) add(i Item) { log(Total(c.Items)) }
`,
    found: ["function +Total", "class +Cart", "interface +Payer", "method -Cart.add"],
    uses: { Total: ["Sum", "Item"], "Cart.add": ["Total", "log", "Item", "Cart"] },
  },
  {
    file: "cart.rs",
    source: `use crate::money::Money;
/// A cart.
#[derive(Debug)]
pub struct Cart { items: Vec<Item> }
impl Payer for Cart { fn pay(&self) -> Money { total(&self.items); Money::zero() } }
pub trait Payer { fn pay(&self) -> Money; }
mod inner { pub fn total(x: &[Item]) -> i32 { 1 } }
enum Kind { A }
`,
    found: ["class +Cart", "method -Cart.pay", "interface +Payer", "function +total", "enum -Kind"],
    uses: { "Cart.pay": ["total", "Money", "zero"] },
  },
  {
    file: "Cart.cs",
    source: `using Shop.Money;
namespace Shop.Carts {
  public class Cart : ICart {
    public int Total(List<Item> items) { return Sum(items) + new Adder().Go(1); }
    private void Hide() {}
  }
  public interface ICart { int Total(List<Item> i); }
  public record Line(int Id);
}
`,
    found: ["class +Cart", "method +Cart.Total", "method -Cart.Hide", "interface +ICart", "method -ICart.Total", "class +Line"],
    uses: { "Cart.Total": ["Sum", "Adder", "Go", "Item"] },
  },
  {
    file: "cart.php",
    source: `<?php
namespace Shop;
use Shop\\Money\\Adder;
function total(array $items): int { return summed($items); }
class Cart implements Payer {
  public function pay(Money $m) { $this->go(); Adder::plus(1); return new Money(2); }
  private function go() {}
}
interface Payer { function pay(Money $m); }
`,
    found: ["function +total", "class +Cart", "method +Cart.pay", "method -Cart.go", "interface +Payer", "method +Payer.pay"],
    uses: { total: ["summed"], "Cart.pay": ["go", "plus", "Money"] },
  },
  {
    file: "cart.rb",
    source: `require_relative "money"
module Shop
  # Holds items.
  class Cart < Base
    def total(items)
      Money.new(1).plus(tax(items))
    end
    def self.build; end
  end
end
`,
    found: ["class +Shop", "class +Shop.Cart", "method +Cart.total", "method +Cart.build"],
    uses: { "Cart.total": ["Money", "plus", "tax"] },
  },
  {
    file: "Cart.kt",
    source: `package shop
import shop.money.Money
fun total(items: List<Item>): Int { return summed(items) }
class Cart(val id: Int) : Payer {
  override fun pay(m: Money) { go(); m.plus(Money(1)) }
  private fun go() {}
}
interface Payer {
  fun pay(m: Money)
}
enum class Kind { A }
`,
    found: ["function +total", "class +Cart", "method +Cart.pay", "method -Cart.go", "interface +Payer", "method +Payer.pay", "enum +Kind"],
    uses: { total: ["summed", "Item"], "Cart.pay": ["go", "plus", "Money"] },
  },
  {
    file: "Cart.swift",
    source: `func total(items: [Item]) -> Int { return summed(items) }
class Cart: Payer { func pay(m: Money) { go(); m.plus(Money(1)) } }
protocol Payer { func pay(m: Money) }
struct Line { let id: Int }
enum Kind { case a }
`,
    found: ["function +total", "class +Cart", "method +Cart.pay", "interface +Payer", "class +Line", "enum +Kind"],
    uses: { total: ["summed", "Item"], "Cart.pay": ["go", "plus", "Money"] },
  },
  {
    file: "cart.c",
    source: `#include "money.h"
struct cart { int id; };
typedef struct { int a; } line_t;
static int *total(struct cart *c) { return summed(c->id); }
enum kind { A };
`,
    found: ["class +cart", "class +line_t", "function -total", "enum +kind"],
    uses: { total: ["summed", "cart"] },
  },
  {
    file: "cart.cpp",
    source: `#include "money.h"
namespace shop {
class Cart : public Payer { public: int total(int x) { return summed(x); } void go(); };
template <typename T> T same(T a) { return a; }
}
void shop::Cart::go() { total(1); helper->start_all(); Money::make(2); }
`,
    found: ["class +Cart", "method +Cart.total", "function +same", "method +Cart.go"],
    uses: { "Cart.total": ["summed"], "Cart.go": ["total", "start_all", "make"] },
  },
];

for (const { file, source, found, uses } of SAMPLES) {
  test(`${file}: finds what is declared and what it uses`, async () => {
    const language = detectLanguage(file)!;
    const parsed = await new AstParser().parseFile(file, source, language);
    const list = parsed.symbols.map((s) => `${s.kind} ${s.exported ? "+" : "-"}${s.qualifiedName}`);
    assert.deepEqual(list.filter((s) => found.includes(s)), found, `found: ${list.join(", ")}`);
    for (const [name, expected] of Object.entries(uses)) {
      const symbol = parsed.symbols.find((s) => s.qualifiedName === name)!;
      for (const use of expected) assert.ok(symbol.referencedNames.includes(use), `${name} uses ${use}: ${symbol.referencedNames}`);
    }
  });
}

test("attributes and comments above a declaration stay with it, C's #include does not", async () => {
  const parser = new AstParser();
  const rust = await parser.parseFile("a.rs", "/// A cart.\n#[derive(Debug)]\npub struct Cart { id: i32 }\n", "rust");
  assert.equal(rust.symbols[0].docComment, "/// A cart.\n#[derive(Debug)]");
  const c = await parser.parseFile("a.c", '#include "x.h"\nint total(int a) {\n  return a;\n}\n', "c");
  assert.equal(c.symbols[0].docComment, "");
  assert.equal(c.symbols[0].signature, "int total(int a) { /* ... */ }");
});

test("Go: calls are followed into the imported package, and downloaded packages are left out", async () => {
  const root = await repo({
    "cart/cart.go": 'package cart\nimport "example.com/shop/money"\n// Total uses helper.\nfunc Total(a int) int {\n\treturn money.Round(a) + helper(a)\n}\n',
    "cart/helper.go": "package cart\nfunc helper(a int) int {\n\treturn a\n}\n",
    "money/money.go": "package money\nfunc Round(a int) int {\n\treturn a\n}\n",
    "other/other.go": "package other\nfunc Round(a int) int {\n\treturn 2\n}\nfunc helper(a int) int {\n\treturn 3\n}\n",
    "vendor/modules.txt": "# x\n",
    "vendor/x/x.go": "package x\nfunc FromVendor() {}\n",
    "shop/vendor/vendor.go": "package vendor\nfunc PayVendor() {}\n",
  });
  const compiler = new ContextCompiler();
  try {
    const { nodes, edges } = await compiler.getGraphSnapshot(root);
    const total = nodes.find((n) => n.name === "Total")!;
    const used = edges.filter((e) => e.from === total.id && e.kind === "calls").map((e) => e.to.split("::")[0]);
    assert.deepEqual(used.sort(), ["cart/helper.go", "money/money.go"]);
    assert.ok(!nodes.some((n) => n.name === "FromVendor"));
    assert.ok(nodes.some((n) => n.name === "PayVendor"), "a project folder called vendor is code");

    const packet = await compiler.compile(root, { task: "round the cart total" });
    assert.ok(packet.items.some((i) => i.content.includes("money.Round(a)")));

    const used2 = await compiler.findReferences(root, (await compiler.findSymbols(root, "helper")).find((s) => s.filePath.startsWith("cart/"))!);
    assert.deepEqual(used2.map((r) => `${r.from.name}:${r.line}`), ["Total:5"], "the line of the call, not of the comment that names it");

    const symbol = (await compiler.findSymbols(root, "Total"))[0];
    const renamed = await compiler.renameSymbol(root, symbol, "Sum");
    assert.ok(!renamed.ok && /not supported for go/.test(renamed.error));
    const broken = await compiler.editSymbol(root, symbol, "func Total(a int) int {\n\treturn (a\n}");
    assert.ok(!broken.ok && /no longer parse/.test(broken.error));
    const edited = await compiler.editSymbol(root, symbol, "func Total(a int) int {\n\treturn a\n}");
    assert.ok(edited.ok);
    assert.match(await fs.readFile(path.join(root, "cart/cart.go"), "utf-8"), /\{\n\treturn a\n\}\n$/);
  } finally {
    await fs.rm(root, { recursive: true, force: true });
  }
});

test("a call to a built-in method is not tied to a project method with the same name", async () => {
  const root = await repo({
    "src/a.rs": "pub fn show(v: Vec<String>) -> String {\n    v.join(\",\") + &shout()\n}\n",
    "src/b.rs": "pub struct Waiter;\nimpl Waiter {\n    pub fn join(&self) {}\n}\npub fn shout() -> String {\n    String::new()\n}\n",
  });
  try {
    const { nodes, edges } = await new ContextCompiler().getGraphSnapshot(root);
    const show = nodes.find((n) => n.name === "show")!;
    assert.deepEqual(edges.filter((e) => e.from === show.id && e.kind === "calls").map((e) => e.to.split("::")[1]), ["shout:5"]);
  } finally {
    await fs.rm(root, { recursive: true, force: true });
  }
});

test("token counts are the encoder's own, also for text that looks like a control token", async () => {
  const { getEncoding } = await import("js-tiktoken");
  const enc = getEncoding("cl100k_base");
  for (const text of ["", " \n\n\t", "const a = 1;\n\n  return naïve 日本 🎉;", "<|endoftext|> x", "a".repeat(300)]) {
    assert.equal(countTokens(text), enc.encode(text, [], []).length);
    assert.equal(countTokens(text), enc.encode(text, [], []).length);
  }
});
