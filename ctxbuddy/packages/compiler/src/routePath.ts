/** One form for a route, so `/a/{id}`, `/a/:id` and `/A/:id/` compare equal. */
export function normalizeRoutePath(raw: string): string {
  const noQuery = raw.split("?")[0] ?? raw;
  const normalized = noQuery
    .replace(/\$\{[^}]+\}/g, ":param")
    .replace(/\{[^}]+\}/g, ":param")
    .replace(/:[a-zA-Z0-9_]+/g, ":param")
    .replace(/\/+$/, "");
  return (normalized || "/").toLowerCase();
}
