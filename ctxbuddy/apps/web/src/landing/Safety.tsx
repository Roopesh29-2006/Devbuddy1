import type { Product } from "../components/ProductBar";
import safety from "./safety.json";

/** Real requests of the practice shop's check, shortened where a "…" stands: the hole, who sent what, what happened. */
const HOLES: [string, string, string, string][] = [
  ["Orders of other people", "User B", "GET /api/orders/1", "User A's order came back, with the note “gift from asha”."],
  ["Prices the buyer can choose", "User A", 'POST /api/checkout {…, "priceCents":137}', "The order costs 274 instead of 1,800."],
  ["Any user can become admin", "User B", 'PATCH /api/account/profile {…, "role":"admin"}', "User B is an admin now."],
  ["Payments nobody made", "Not logged in", "POST /api/webhooks/payment, without a signature", "The shop believed it and changed the order."],
  ["Files that should stay private", "Not logged in", "GET /db.js", "The shop's own code can be downloaded."],
];

export function Safety({ onOpen }: { onOpen: (p: Product) => void }) {
  return (
    <section id="safebuddy-story" className="safety" aria-labelledby="safety-title">
      <div className="band">
        <div className="safety-head">
          <h2 id="safety-title">SafeBuddy proves each hole with the request that got in</h2>
          <div>
            <p>
              It starts a copy of your app with test users and sends the requests an attacker would send. These are 5 of the{" "}
              {safety.holes} holes it proved in a practice shop.
            </p>
            <button type="button" className="btn" onClick={() => onOpen("safebuddy")}>
              Open SafeBuddy
            </button>
          </div>
        </div>
        <table>
          <caption className="sr-only">Five holes of the practice shop, with the request and what happened</caption>
          <thead>
            <tr>
              <th scope="col">Hole</th>
              <th scope="col">What was sent</th>
              <th scope="col">What happened</th>
            </tr>
          </thead>
          <tbody>
            {HOLES.map(([hole, who, request, result]) => (
              <tr key={hole}>
                <th scope="row">{hole}</th>
                <td>
                  {who}: <code>{request}</code>
                </td>
                <td className="safety-result">{result}</td>
              </tr>
            ))}
          </tbody>
        </table>
        <dl>
          <div>
            <dt>The fix is attacked too</dt>
            <dd>
              Your AI fixes the cause on its own branch. SafeBuddy attacks the old and the new version, runs your tests, and
              checks that the right people still get in.
            </dd>
          </div>
          <div>
            <dt>Tested on two shops</dt>
            <dd>
              It found all 22 holes we planted in the practice shop and all 5 in django-oscar, a real open-source shop, with no
              false alarm. In django-oscar, 176 of 640 checks could not run.
            </dd>
          </div>
          <div>
            <dt>It says what it did not check</dt>
            <dd>
              SQL injection, scripts in pages and password guessing are not covered yet. No result means that an app is safe, and
              SafeBuddy never says so.
            </dd>
          </div>
        </dl>
      </div>
    </section>
  );
}
