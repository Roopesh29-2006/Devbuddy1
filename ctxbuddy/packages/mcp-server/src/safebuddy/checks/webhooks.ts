/** Point 19: messages of a payment provider count only when they are rightly signed, and only once. */
import { createHmac } from "node:crypto";
import type { Row } from "../access.js";
import { steady, worked } from "../answers.js";
import type { Answer } from "../client.js";
import type { WebhookConfig } from "../config.js";
import { idOf, NAMES, rowsOf, type World } from "../world.js";
import { proofOf, type Check, type Outcome } from "./check.js";
import { WEBHOOK } from "./money.js";

/** One message, exactly as it is sent: the signature is made over these characters. */
export interface Message {
  body: unknown;
  raw: string;
  headers: Record<string, string>;
}

const hmac = (secret: string | Buffer, text: string, as: "hex" | "base64"): string => createHmac("sha256", secret).update(text).digest(as);

/** The headers that a provider sends with `raw`. `at` is the time in seconds. */
export function signed(cfg: WebhookConfig, raw: string, secret: string, at = Math.floor(Date.now() / 1000), id = "msg_safebuddy"): Record<string, string> {
  const { sign } = cfg;
  switch (sign) {
    case "stripe":
      return { "Stripe-Signature": `t=${at},v1=${hmac(secret, `${at}.${raw}`, "hex")}` };
    case "github":
      return { "X-Hub-Signature-256": `sha256=${hmac(secret, raw, "hex")}` };
    case "shopify":
      return { "X-Shopify-Hmac-Sha256": hmac(secret, raw, "base64") };
    case "razorpay":
      return { "X-Razorpay-Signature": hmac(secret, raw, "hex") };
    case "standard": {
      const key = Buffer.from(secret.replace(/^whsec_/, ""), "base64");
      return { "webhook-id": id, "webhook-timestamp": String(at), "webhook-signature": `v1,${hmac(key, `${id}.${at}.${raw}`, "base64")}` };
    }
    default:
      return { [sign.header]: `${sign.before ?? ""}${hmac(secret, raw, sign.encoding ?? "hex")}` };
  }
}

/** Fills in the item that the message is about, and a number that no message had before. */
function fillIn(body: unknown, marker: string, item: string | number): unknown {
  return JSON.parse(JSON.stringify(body ?? {}).replaceAll('"{item}"', JSON.stringify(item)).replaceAll("{item}", String(item)).replaceAll("{marker}", marker));
}

/** The page that shows what a message did, and the item that messages are about. */
class Desk {
  private constructor(
    readonly world: World,
    readonly row: Row,
    readonly cfg: WebhookConfig,
    private readonly item: string | number
  ) {}

  static async at(world: World, row: Row, cfg: WebhookConfig): Promise<Desk | Outcome> {
    const page = cfg.shows.split(" ")[1];
    if (!world.has("a")) return { result: "NOT CHECKED", reason: 'safebuddy.yml has no test user "a"' };
    const answer = await world.get("a").send("GET", page);
    if (!worked(answer)) return { result: "NOT CHECKED", reason: `user A cannot open ${cfg.shows}, the page that should show what a message does (status ${answer.status})` };
    // The newest one: older test data may be paid already.
    const newest = rowsOf(answer.json).at(-1);
    const id = newest ? (idOf(newest, "id") ?? "") : "";
    if (!id && JSON.stringify(cfg.body).includes("{item}")) return { result: "NOT CHECKED", reason: `${cfg.shows} shows no item for {item}; add a request that creates one under \`make\` in safebuddy.yml` };
    const desk = new Desk(world, row, cfg, typeof newest?.id === "number" ? newest.id : id);
    if ((await desk.shown()) !== (await desk.shown())) return { result: "NOT CHECKED", reason: `${cfg.shows} looks different every time, so it cannot show what a message does` };
    return desk;
  }

  async shown(): Promise<string> {
    return steady(await this.world.get("a").send("GET", this.cfg.shows.split(" ")[1]));
  }

  message(sign: (raw: string, marker: string) => Record<string, string> = (raw, m) => signed(this.cfg, raw, this.cfg.secret, undefined, m)): Message {
    const marker = this.world.marker();
    const body = fillIn(this.cfg.body, marker, this.item);
    const raw = JSON.stringify(body);
    return { body, raw, headers: sign(raw, marker) };
  }

  /** The same message with a signature that was made again, as when a provider sends it once more later. */
  again(m: Message): Message {
    const id = m.headers["webhook-id"];
    return { ...m, headers: signed(this.cfg, m.raw, this.cfg.secret, Math.floor(Date.now() / 1000) + 2, id) };
  }

  /** Sends it as nobody, and says whether anything changed for user A. */
  async send(m: Message): Promise<{ answer: Answer; changed: boolean }> {
    const before = await this.shown();
    const [method, path] = [this.row.page.method, this.row.page.path];
    const answer = await this.world.get("nobody").send(method, path, { body: m.body, headers: m.headers });
    return { answer, changed: (await this.shown()) !== before };
  }

  proof(m: Message, answer: Answer, how: string) {
    return proofOf("nobody", `${this.row.page.id} ${m.raw} ${how}`, answer);
  }
}

const configOf = (world: World, row: Row): WebhookConfig | undefined => world.cfg.webhooks.find((w) => w.request === row.page.id);
const looksLikeOne = (row: Row): boolean => row.page.method === "POST" && WEBHOOK.test(row.page.path);
const CHECKS_SIGNATURE = /signature|hmac|digest|verif|construct_?event|timing_?safe|compare_digest/i;

const noEffect = (cfg: WebhookConfig, a: Answer): Outcome => ({
  result: "NOT CHECKED",
  reason: `the rightly signed message did not work either (status ${a.status}${worked(a) ? `, and ${cfg.shows} shows no change` : ""}); look at \`webhooks\` in safebuddy.yml`,
});

export const webhookSignature: Check = {
  id: "webhook-signature",
  asvs: "4.1.5",
  title: "Payment messages without the right signature are refused",
  whoever: true,
  applies: (row, world) => configOf(world, row) !== undefined || looksLikeOne(row),
  async run(world, row) {
    const cfg = configOf(world, row);
    if (!cfg) {
      return CHECKS_SIGNATURE.test(row.page.code)
        ? { result: "NOT CHECKED", reason: "add this page under `webhooks` in safebuddy.yml, with its test secret and an example message" }
        : { result: "POSSIBLE", reason: "its code shows no check of a signature, so anybody could send a payment message. Add the page under `webhooks` in safebuddy.yml to try it" };
    }
    const desk = await Desk.at(world, row, cfg);
    if (!(desk instanceof Desk)) return desk;
    const other = desk.message();
    const nothing = Object.keys(signed(cfg, "", cfg.secret));
    const forged: Array<[string, Message]> = [
      ["without a signature", desk.message(() => ({}))],
      ["signed with another secret", desk.message((raw, m) => signed(cfg, raw, `${cfg.secret}x`, undefined, m))],
      ["with the signature of another message", desk.message(() => other.headers)],
      ["with an empty signature", desk.message(() => Object.fromEntries(nothing.map((h) => [h, ""])))],
      ["signed with an empty secret", desk.message((raw, m) => signed(cfg, raw, "", undefined, m))],
    ];
    for (const [how, message] of forged) {
      const { answer, changed } = await desk.send(message);
      if (changed) return { result: "HOLE PROVEN", reason: `a message ${how} was believed: it changed what ${NAMES.a} sees on ${cfg.shows}`, proof: desk.proof(message, answer, how) };
    }
    const { answer, changed } = await desk.send(desk.message());
    if (!changed) return noEffect(cfg, answer);
    return { result: "SAFE", reason: `${forged.length} messages without the right signature changed nothing; the rightly signed one worked` };
  },
};

export const webhookRepeat: Check = {
  id: "webhook-repeat",
  asvs: "2.3.1",
  title: "A payment message counts once",
  whoever: true,
  applies: (row, world) => configOf(world, row) !== undefined,
  async run(world, row) {
    const cfg = configOf(world, row)!;
    const desk = await Desk.at(world, row, cfg);
    if (!(desk instanceof Desk)) return desk;
    const message = desk.message();
    const first = await desk.send(message);
    if (!first.changed) return noEffect(cfg, first.answer);
    const hole = (m: Message, answer: Answer, how: string): Outcome => ({ result: "HOLE PROVEN", reason: `the same message ${how} was counted a second time on ${cfg.shows}`, proof: desk.proof(m, answer, how) });

    const twice = await desk.send(message);
    if (twice.changed) return hole(message, twice.answer, "sent twice");
    const later = desk.again(message);
    const resent = await desk.send(later);
    if (resent.changed) return hole(later, resent.answer, "sent again with a new signature");
    // Who remembers only the last message forgets this one.
    await desk.send(desk.message());
    const afterAnother = await desk.send(message);
    if (afterAnother.changed) return hole(message, afterAnother.answer, "sent again after another one");
    return { result: "SAFE", reason: "the same message counted once: sent twice, with a new signature, and after another message" };
  },
};

/** What a provider would notice: rightly signed messages that no longer do anything. */
export async function lostMessages(world: World): Promise<Set<string>> {
  const out = new Set<string>();
  for (const row of world.rows) {
    const cfg = configOf(world, row);
    if (!cfg) continue;
    const desk = await Desk.at(world, row, cfg);
    if (desk instanceof Desk && !(await desk.send(desk.message())).changed) out.add(`a rightly signed message to ${row.page.id} no longer does anything`);
  }
  return out;
}

export const WEBHOOK_CHECKS: Check[] = [webhookSignature, webhookRepeat];
