import { Activity, FolderGit2, Home, ShieldCheck, Terminal } from "lucide-react";

export type Product = "home" | "ctx" | "devbuddy" | "safebuddy" | "project";

const HASH: Record<Product, string> = { home: "", ctx: "#ctxbuddy", devbuddy: "#devbuddy", safebuddy: "#safebuddy", project: "#project" };

/** The product in the address bar (#ctxbuddy / #devbuddy / #safebuddy / #project), so a reload or a shared link keeps it. */
export function productFromHash(hash: string): Product {
  if (hash === "#ctxbuddy") return "ctx";
  if (hash === "#devbuddy") return "devbuddy";
  if (hash === "#safebuddy") return "safebuddy";
  if (hash === "#project") return "project";
  return "home";
}

export function productHash(p: Product): string {
  return HASH[p];
}

const ITEMS: { id: Product; label: string; icon: typeof Home; active: string }[] = [
  { id: "home", label: "Home", icon: Home, active: "bg-zinc-100 text-zinc-950" },
  { id: "ctx", label: "CTXbuddy", icon: Terminal, active: "bg-emerald-400 text-zinc-950" },
  { id: "devbuddy", label: "DevBuddy", icon: Activity, active: "bg-sky-400 text-zinc-950" },
  { id: "safebuddy", label: "SafeBuddy", icon: ShieldCheck, active: "bg-zinc-100 text-zinc-950" },
  { id: "project", label: "My project", icon: FolderGit2, active: "bg-zinc-100 text-zinc-950" },
];

export function ProductBar({ product, onChange }: { product: Product; onChange: (p: Product) => void }) {
  return (
    <div className="relative z-40 flex items-center justify-between gap-2 border-b border-white/10 bg-[#060608] px-3 py-2 sm:gap-3 sm:px-4">
      <button
        type="button"
        onClick={() => onChange("home")}
        className="flex items-center gap-2 font-mono text-sm font-bold tracking-tight text-zinc-100 cursor-pointer"
      >
        <span>CTX</span>
        <span className="text-zinc-500">×</span>
        <span>DevBuddy</span>
      </button>
      <nav aria-label="Product" className="flex items-center gap-0.5 rounded-xl border border-white/10 bg-[#121218] p-1 sm:gap-1">
        {ITEMS.map(({ id, label, icon: Icon, active }) => (
          <button
            key={id}
            type="button"
            aria-label={label}
            aria-current={product === id ? "page" : undefined}
            onClick={() => onChange(id)}
            className={`flex items-center gap-1.5 rounded-lg px-2 py-1.5 text-sm font-semibold transition sm:px-3 cursor-pointer ${
              product === id ? active : "text-zinc-400 hover:text-zinc-100 hover:bg-white/[0.05]"
            }`}
          >
            <Icon className="w-4 h-4" />
            <span className={product === id ? "whitespace-nowrap" : "hidden sm:inline"}>{label}</span>
          </button>
        ))}
      </nav>
    </div>
  );
}

/** The same bar on the light pages. DevBuddy keeps the one above. */
export function SiteBar({ product, onChange }: { product: Product; onChange: (p: Product) => void }) {
  return (
    <div className="sticky top-0 z-40 flex h-(--bar) items-center justify-between gap-3 border-b border-line bg-ground px-3 sm:px-[clamp(20px,4vw,56px)]">
      <button type="button" onClick={() => onChange("home")} className="min-h-11 cursor-pointer whitespace-nowrap text-[1.0625rem] font-bold tracking-tight max-[430px]:hidden">
        CTX × DevBuddy
      </button>
      <nav aria-label="Product" className="flex h-full gap-1 max-[430px]:w-full max-[430px]:justify-between max-[430px]:gap-0 sm:gap-3">
        {ITEMS.map(({ id, label }) => (
          <button
            key={id}
            type="button"
            aria-current={product === id ? "page" : undefined}
            onClick={() => onChange(id)}
            className={`h-full cursor-pointer whitespace-nowrap border-y-3 border-transparent px-1.5 text-[0.9375rem] max-[430px]:px-1 max-[430px]:text-[0.8125rem] sm:px-2 ${
              product === id ? "border-b-ink font-semibold text-ink" : "font-medium text-ink-2 hover:text-ink"
            }`}
          >
            {label}
          </button>
        ))}
      </nav>
    </div>
  );
}
