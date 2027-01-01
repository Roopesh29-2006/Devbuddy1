/** Filling in the HTML forms of an app the way a visitor does. */

const decode = (s: string) =>
  s.replace(/&quot;/g, '"').replace(/&#x27;|&#39;/g, "'").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");

function attribute(tag: string, name: string): string | undefined {
  const m = new RegExp(`\\s${name}=(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, "i").exec(tag);
  return m ? decode(m[1] ?? m[2] ?? m[3]) : undefined;
}

const formsIn = (html: string): string[] => html.match(/<form\b[\s\S]*?<\/form>/gi) ?? [];

/** Hidden fields of the form in `html` that has a field called one of `names`, or of the first form. */
export function hiddenFields(html: string, names: string[]): Record<string, string> {
  const forms = formsIn(html);
  const form = forms.find((f) => names.some((n) => f.includes(`name="${n}"`))) ?? forms[0] ?? "";
  const out: Record<string, string> = {};
  for (const [input] of form.matchAll(/<input\b[^>]*>/gi)) {
    const name = attribute(input, "name");
    if (name && attribute(input, "type")?.toLowerCase() === "hidden") out[name] = attribute(input, "value") ?? "";
  }
  return out;
}

/** Text that has to keep its form to be accepted. */
const KEEPS = /mail|phone|post_?code|zip|country|url|slug|date|price|number|quantity|username/i;

/**
 * The body of the form that is sent to `address`; `own` says that `html` is that page itself, where a
 * form without an address leads back to it. The protection against other sites is left out: each
 * visitor sends their own.
 */
export function fillForm(html: string, address: string, own: boolean, marker: string): Record<string, string> | undefined {
  const form = formsIn(html).find((f) => {
    const open = /^<form\b[^>]*>/i.exec(f)?.[0] ?? "";
    const action = attribute(open, "action");
    if (attribute(open, "method")?.toLowerCase() !== "post") return false;
    return action === address || (own && (!action || action === "." || action.startsWith("?")));
  });
  if (!form) return undefined;
  const out: Record<string, string> = {};
  for (const [tag] of form.matchAll(/<(?:input|button)\b[^>]*>/gi)) {
    const name = attribute(tag, "name");
    const type = (attribute(tag, "type") ?? "text").toLowerCase();
    const value = attribute(tag, "value") ?? "";
    if (!name || /csrf/i.test(name) || type === "file" || type === "reset") continue;
    if ((type === "checkbox" || type === "radio") && !/\schecked/i.test(tag)) continue;
    const text = type === "text" || type === "search";
    if (type === "email" && !value) out[name] = `${marker}@safebuddy.test`;
    else if (type === "password") out[name] = "";
    else out[name] ??= text && !KEEPS.test(name) ? marker : value;
  }
  for (const [area, open, value] of form.matchAll(/(<textarea\b[^>]*>)([\s\S]*?)<\/textarea>/gi)) {
    const name = attribute(open, "name");
    if (name && area) out[name] = KEEPS.test(name) ? decode(value.trim()) : marker;
  }
  for (const [, open, options] of form.matchAll(/(<select\b[^>]*>)([\s\S]*?)<\/select>/gi)) {
    const name = attribute(open, "name");
    const all = options.match(/<option\b[^>]*>/gi) ?? [];
    const chosen = all.find((o) => /\sselected/i.test(o)) ?? all.find((o) => attribute(o, "value"));
    if (name && chosen) out[name] = attribute(chosen, "value") ?? "";
  }
  return out;
}
