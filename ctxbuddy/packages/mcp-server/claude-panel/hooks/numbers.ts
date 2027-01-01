import type { Limit, Totals } from '../types'
import { short } from './packet'

const MINUTE = 60_000
const HOUR = 60 * MINUTE
const DAY = 24 * HOUR
export const FIVE_HOURS = 5 * HOUR
export const WEEK = 7 * DAY

export const clamp = (n: number, low: number, high: number): number => Math.min(high, Math.max(low, n))

/** The chat's window in tokens and in percent. `null` until Claude answered once. */
export type Share = {
  used: number | null
  /** What CTX kept out: part of `left`, as it would be used without CTX. */
  saved: number
  left: number | null
  /** Widths of the bar, in whole percent. */
  usedWidth: number
  savedWidth: number
}

export function share(t: Totals): Share {
  const saved = Math.max(0, t.whole - t.used) + Math.max(0, t.outputBefore - t.outputAfter)
  if (t.tokens === null || t.window <= 0) return { used: null, saved, left: null, usedWidth: 0, savedWidth: 0 }
  const left = Math.max(0, t.window - t.tokens)
  const width = (tokens: number) => (tokens > 0 ? Math.max(1, Math.round((tokens / t.window) * 100)) : 0)
  const usedWidth = Math.min(100, width(t.tokens))
  return { used: t.tokens, saved, left, usedWidth, savedWidth: Math.min(100 - usedWidth, width(saved)) }
}

/** 1h 5m, 3d 4h, 12m. */
export function duration(ms: number): string {
  const minutes = Math.max(1, Math.round(ms / MINUTE))
  const days = Math.floor(minutes / 1440)
  const hours = Math.floor((minutes % 1440) / 60)
  if (days > 0) return hours > 0 ? `${days}d ${hours}h` : `${days}d`
  if (hours > 0) return minutes % 60 > 0 ? `${hours}h ${minutes % 60}m` : `${hours}h`
  return `${minutes}m`
}

/** Keeps the value before the last change, so that a ring can move from it. */
export function limit(before: Limit | null, now: { percentUsed: number; resetsAt?: string } | undefined): Limit | null {
  if (!now) return before
  const used = clamp(Math.round(now.percentUsed), 0, 100)
  const at = now.resetsAt === undefined ? NaN : Date.parse(now.resetsAt)
  return { used, was: before === null ? 0 : before.used === used ? before.was : before.used, resetsAt: Number.isNaN(at) ? null : at }
}

type Window = { label: string; percentUsed: number; resetsAt?: string }

/** The plan's limits in the answer of the desktop app, the same as in its usage box. */
export function readPlan(text: string): { fiveHour: Window | undefined; week: Window | undefined } | null {
  try {
    const { plan } = JSON.parse(text) as { plan?: { status?: string; windows?: Window[] } }
    if (plan?.status !== 'ok' || !Array.isArray(plan.windows)) return null
    const windows = plan.windows.filter(w => typeof w.percentUsed === 'number')
    const fiveHour = windows.find(w => /^5-hour/i.test(w.label))
    const weeks = windows.filter(w => /^weekly/i.test(w.label))
    const week = weeks.find(w => /all models/i.test(w.label)) ?? weeks[0]
    return fiveHour || week ? { fiveHour, week } : null
  } catch {
    return null
  }
}

/** When the limit starts again, in words. */
export function resets(l: Limit, now: number): string {
  if (l.resetsAt === null) return ''
  return l.resetsAt > now ? `resets in ${duration(l.resetsAt - now)}` : 'has reset, new number after the next answer'
}

/** A small chat is sent again for little. */
const LARGE_CHAT = 50_000
/** From here on, `/compact` before a break costs less than sending the whole chat again after it (Opus list prices). */
export const WORTH_COMPACT = 250_000
/** Before that there is nothing to hurry about. */
const SOON = 15 * MINUTE

/**
 * Claude keeps a chat in memory for an hour after each message (five minutes with some accounts).
 * Until then a message costs little, and after it the whole chat is sent again at the full price.
 */
export function memory(t: Totals, now: number): { isOver: boolean; left: string; again: string } | null {
  if (t.keptUntil === null || t.sentAgain < LARGE_CHAT) return null
  const left = t.keptUntil - now
  return { isOver: left <= 0, left: duration(left), again: short(t.sentAgain) }
}

/** Only what a person can still act on: the last minutes, and what the next message costs after them. */
export const isMemoryNews = (t: Totals, now: number): boolean => t.keptUntil !== null && memory(t, now) !== null && t.keptUntil - now <= SOON

/** Whether the limit lasts until its reset when work goes on as fast as so far. */
export function pace(l: Limit, length: number, measured: number, now: number): { text: string; isShort: boolean } | null {
  if (l.resetsAt === null || l.resetsAt <= now) return null
  if (l.used === 100) return { text: 'Nothing left until the reset.', isShort: true }
  const elapsed = length - (l.resetsAt - measured)
  // Too early to tell: a few minutes of work say nothing about five hours.
  if (elapsed < length * 0.1 || l.used === 0) return null
  const ends = measured + ((100 - l.used) * elapsed) / l.used
  if (ends >= l.resetsAt) return { text: 'At this pace it lasts until the reset.', isShort: false }
  return { text: ends <= now ? 'At this pace it is almost used up.' : `At this pace it is used up in about ${duration(ends - now)}.`, isShort: true }
}

export const tokens = (n: number | null): string => (n === null ? '-' : short(n))
