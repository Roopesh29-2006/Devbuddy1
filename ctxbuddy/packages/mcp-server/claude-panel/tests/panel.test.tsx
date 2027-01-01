import { expect, mock, test } from 'claude-code/testing'

import { FIVE_HOURS, duration, isMemoryNews, limit, memory, pace, readPlan, resets, share } from '../hooks/numbers'
import { howMuchWasSent, readPacket, readSavings, short } from '../hooks/packet'
import { ring } from '../hooks/view'
import type { Totals } from '../types'

const TEXT = `# Compiled Context Packet
- Task: Diagnose why the orders page (GET /api/orders) is slow
- Budget: 487/4000 tokens (whole files: 869, saved 44%)
- Route: diagnose step, small job, stay in the current chat

// [full] server.js:18-29 GET /api/orders - named in the request
app.get('/api/orders', async (req, res) => {
  // a comment: with a colon
  res.json(await db.findOrders());
});

// [outline] src/db.ts:4-90 Db - called by GET /api/orders
class Db {
  findOrders() ... // 10-20
}

// Not sent, but may matter too (expand_symbols gets their code):
// src/money.ts: toCents:4, format:19`

const BASE = {
  plugin: 'ctx-panel',
  props: {
    hasSurvey: false,
    isCollapsed: false,
    isWorking: false,
    maxRows: 14,
    bodyColumns: 100,
    scroll: { offset: 0, bodyRows: 13 },
    view: {},
  },
} as const
const BAND = { ...BASE, component: 'AbovePrompt' } as const
test('a packet is read as Claude got it', () => {
  const p = readPacket(TEXT, false)!
  expect(p.used).toBe(487)
  expect(p.whole).toBe(869)
  expect(p.pieces.map(x => [x.how, x.file, x.lines, x.name, x.why])).toEqual([
    ['full', 'server.js', '18-29', 'GET /api/orders', 'named in the request'],
    ['outline', 'src/db.ts', '4-90', 'Db', 'called by GET /api/orders'],
  ])
  expect(p.others).toEqual(['src/money.ts: toCents, format'])
  expect(readPacket('Error: no such folder', false)).toBe(null)
})

test('a file Claude opens is matched with what was sent', () => {
  const p = [readPacket(TEXT, false)!]
  expect(howMuchWasSent('C:\\shop\\server.js', p).had).toBe('full')
  expect(howMuchWasSent('C:\\shop\\src\\db.ts', p).had).toBe('part')
  expect(howMuchWasSent('C:\\shop\\src\\money.ts', p).had).toBe('named')
  expect(howMuchWasSent('C:\\shop\\src\\other.ts', p)).toEqual({ file: 'src/other.ts', had: 'no' })
})

test('only this project and this chat count as savings', () => {
  const at = (minute: number, cwd: string) => JSON.stringify({ at: new Date(minute * 60_000).toISOString(), cwd, before: 100, after: 40 })
  const log = ['cut line"}', at(5, 'C:\\shop'), at(5, 'C:\\shop\\api'), at(5, 'C:\\shop2'), at(1, 'C:\\shop'), ''].join('\n')
  expect(readSavings(log, 'C:/shop', 2 * 60_000)).toEqual({ before: 200, after: 80 })
})

const HOUR = 3_600_000
const T: Totals = {
  packets: 0, used: 0, whole: 0, outputBefore: 0, outputAfter: 0, usd: null,
  tokens: null, window: 200_000, modelWindow: 200_000, shortensAt: null, fiveHour: null, week: null, keptUntil: null, sentAgain: 0, at: 0,
}

test('the bar is the window: used, saved by CTX, and the rest', () => {
  expect(share(T)).toEqual({ used: null, saved: 0, left: null, usedWidth: 0, savedWidth: 0 })
  expect(share({ ...T, tokens: 50_000 })).toEqual({ used: 50_000, saved: 0, left: 150_000, usedWidth: 25, savedWidth: 0 })
  const saving = { ...T, tokens: 50_000, used: 1_000, whole: 9_000, outputBefore: 20_000, outputAfter: 8_000 }
  expect(share(saving)).toEqual({ used: 50_000, saved: 20_000, left: 150_000, usedWidth: 25, savedWidth: 10 })
  // The bar never gets longer than the window, and a small saving is still seen.
  expect(share({ ...saving, tokens: 190_000, whole: 90_000 }).savedWidth).toBe(5)
  expect(share({ ...T, tokens: 1_000, window: 1_000_000, used: 10, whole: 20 })).toMatchObject({ usedWidth: 1, savedWidth: 1 })
  // A packet that is larger than its files is no saving.
  expect(share({ ...T, tokens: 1, used: 90, whole: 20 }).saved).toBe(0)
})

test('the memory of a large chat is news only when it is about to end, or over', () => {
  const t = { ...T, keptUntil: HOUR, sentAgain: 240_000 }
  expect(memory(t, 0)).toEqual({ isOver: false, left: '1h', again: '240k' })
  expect([0, 44, 45, 59, 60, 600].map(m => isMemoryNews(t, m * 60_000))).toEqual([false, false, true, true, true, true])
  expect(memory(t, HOUR)?.isOver).toBe(true)
  // A small chat, or an older Claude Code that does not tell.
  expect(isMemoryNews({ ...t, sentAgain: 30_000 }, HOUR)).toBe(false)
  expect(isMemoryNews({ ...t, keptUntil: null }, HOUR)).toBe(false)
})

test('numbers and times are short', () => {
  expect([999, 12_345, 99_960, 350_400, 999_600, 1_000_000, 1_250_000].map(short)).toEqual(['999', '12.3k', '100k', '350k', '1M', '1M', '1.25M'])
  expect([20_000, 12 * 60_000, HOUR, 2.5 * HOUR, 24 * HOUR, 76 * HOUR].map(duration)).toEqual(['1m', '12m', '1h', '2h 30m', '1d', '3d 4h'])
})

test('a limit keeps its last value for the ring, and its reset time', () => {
  const first = limit(null, { percentUsed: 30.4, resetsAt: '1970-01-01T05:00:00Z' })!
  expect(first).toEqual({ used: 30, was: 0, resetsAt: 5 * HOUR })
  const same = limit(first, { percentUsed: 30.4, resetsAt: '1970-01-01T05:00:00Z' })!
  expect(ring(same, 38)).toBe(ring(first, 38))
  expect(limit(first, { percentUsed: 40 })).toEqual({ used: 40, was: 30, resetsAt: null })
  expect(limit(first, { percentUsed: 120 })!.used).toBe(100)
  expect(limit(first, undefined)).toEqual(first)
  expect(limit(null, undefined)).toBe(null)
  expect(resets(first, 3 * HOUR)).toBe('resets in 2h')
  expect(resets(first, 6 * HOUR)).toBe('has reset, new number after the next answer')
})

test('the pace says whether a limit lasts', () => {
  const at = 2 * HOUR
  const l = (used: number) => ({ used, was: 0, resetsAt: 5 * HOUR })
  expect(pace(l(20), FIVE_HOURS, at, at)).toEqual({ text: 'At this pace it lasts until the reset.', isShort: false })
  // 80% in 2 hours: the last 20% takes half an hour.
  expect(pace(l(80), FIVE_HOURS, at, at)).toEqual({ text: 'At this pace it is used up in about 30m.', isShort: true })
  expect(pace(l(100), FIVE_HOURS, at, at)?.isShort).toBe(true)
  // Too early to tell, unknown, or over.
  expect(pace(l(10), FIVE_HOURS, 0.2 * HOUR, 0.2 * HOUR)).toBe(null)
  expect(pace({ ...l(80), resetsAt: null }, FIVE_HOURS, at, at)).toBe(null)
  expect(pace(l(80), FIVE_HOURS, at, 6 * HOUR)).toBe(null)
})

const APP = (five: number, week: number) =>
  JSON.stringify({
    plan: {
      status: 'ok',
      windows: [
        { label: '5-hour limit', percentUsed: five, resetsAt: '1970-01-01T05:00:00.000Z' },
        { label: 'Weekly · Opus', percentUsed: 5 },
        { label: 'Weekly · all models', percentUsed: week, resetsAt: '1970-01-05T00:00:00.000Z' },
      ],
    },
  })

test("the app's own limits are read, or none", () => {
  expect(readPlan(APP(44, 64))?.fiveHour?.percentUsed).toBe(44)
  expect(readPlan(APP(44, 64))?.week?.percentUsed).toBe(64)
  expect(readPlan('{"plan":{"status":"unavailable"}}')).toBe(null)
  expect(readPlan('{"plan":{"status":"ok","windows":[]}}')).toBe(null)
  expect(readPlan('no such tool')).toBe(null)
})

test('the card follows the chat, and its details unfold in it', async ($, on) => {
  const clock = mock.clock(on, { now: 2 * HOUR })
  const usage = {
    startedAt: 0,
    context: { window: 200_000, percent: 12, tokens: 24_000 },
    rateLimits: [
      { kind: 'five_hour', percentUsed: 30.4, resetsAt: '1970-01-01T05:00:00Z' },
      { kind: 'seven_day', percentUsed: 80, resetsAt: '1970-01-05T00:00:00Z' },
    ],
    cost: { usd: 0.42 },
  }
  on('command.register', () => ({ value: { command: 'ctx' } }))
  on('session.start', (_, e) => ({ cwd: e.cwd }))
  on('session.measure', (_, e) => ({ changed: e.changed }))
  on('tool.call', (_, e) => (e.tool === 'Read' ? { result: {}, text: 'code' } : { result: {}, text: TEXT }))
  on('ui.render', ($, e) => {
    const { Text } = $.ui.resolve(e)

    return <Text>engine</Text>
  })
  let asked: unknown[] = []
  on('session.usage', (_, e) => {
    asked.push(e.breakdown)

    return { value: usage as never }
  })
  let isApp = false
  on('mcp.call', () => {
    if (!isApp) throw new Error('no such server')

    return { value: { content: [{ type: 'text', text: APP(44, 64) }], isError: false } } as never
  })
  on('env.get', () => ({ value: undefined }))
  on('turn.complete', () => ({ text: '' }))
  await $.session.start({ cwd: 'C:\\shop', surface: 'desktop', isInteractive: true })

  // Typed loosely: the full list of tools is too much for the type checker.
  const tool = $.tool as unknown as { call: (input: object) => Promise<unknown> }
  const texts = async (ui: { drawn: () => Promise<unknown> }) => JSON.stringify(await ui.drawn())
  const first = await $.ui.mount({ ...BAND, surface: 'desktop' })
  const empty = await texts(first)
  for (const text of ['"used"', '"24.0k"', '"saved"', '"0"', '"left"', '"176k"', '"Claude"', ', 70% left', 'Nothing yet.', 'Resets in 3h.']) {
    expect(empty).toContain(text)
  }
  expect(empty).toContain('Claude 5-hour limit: 30% used, 70% left')
  expect(empty).toContain('Claude weekly limit: 80% used, 20% left')

  // Without the app the last answer counts. With it, its numbers do, also when only other chats used the limit.
  isApp = true
  await clock.advance(6 * 60_000)
  expect(await texts(first)).toContain('Claude 5-hour limit: 44% used, 56% left')
  expect(await texts(first)).toContain('Claude weekly limit: 64% used, 36% left')

  // The time to the reset counts down with nobody doing anything.
  await clock.advance(54 * 60_000)
  expect(await texts(first)).toContain('Resets in 2h.')

  // The window that the chat can use counts, not the model's larger one, and it stays known between two answers.
  asked = []
  Object.assign(usage.context, { window: 1_000_000, breakdown: { rawMaxTokens: 400_000, isAutoCompactEnabled: true, autoCompactThreshold: 370_000 } })
  await $.session.measure({ context: usage.context, rateLimits: [], changed: ['context'] })
  expect(await texts(first)).toContain('"376k"')
  expect(await texts(first)).toContain('At 370k used, Claude shortens')
  Reflect.deleteProperty(usage.context, 'breakdown')
  await clock.advance(20_000)
  await tool.call({ tool: 'Bash', command: 'ls' })
  expect(asked).toEqual(['summary', undefined])
  expect(await texts(first)).toContain('"376k"')

  // A new measurement moves the card.
  usage.context.tokens = 60_000
  await $.session.measure({ context: usage.context, rateLimits: [], changed: ['context'] })
  expect(await texts(first)).toContain('"60.0k"')
  await first.unmount()

  for (const surface of ['terminal', 'desktop', 'vscode', 'mobile'] as const) {
    await tool.call({ tool: 'mcp__ctx-compile__compile_context', task: 'orders' })
    await tool.call({ tool: 'Read', file_path: 'C:\\shop\\src\\other.ts' })

    const band = await $.ui.mount({ ...BAND, surface: surface as 'desktop' })
    const folded = await texts(band)
    expect(folded).toContain('"saved"')
    expect(folded).not.toContain('Claude opened')

    await band.press({ key: 'open' })
    const unfolded = await texts(band)
    for (const text of ['"Hide"', 'resets in 2h', 'Cost of this chat', 'instead of', 'Diagnose why the orders page', 'all of it, named in the request', 'Claude opened src/other.ts', 'CTX had missed it']) {
      expect(unfolded).toContain(text)
    }

    await band.press({ key: 'open' })
    expect(await texts(band)).not.toContain('Claude opened')
    await band.unmount()
  }

  // Claude's memory of a large chat: silent at first, then the last minutes, then what the next message sends again.
  const late = await $.ui.mount({ ...BAND, surface: 'desktop' })
  const kept = { isWarm: true, ttl: '1h', expiresAt: 4 * HOUR + 20_000, recacheTokens: 240_000 }
  Object.assign(usage, { promptCache: kept })
  await $.session.measure({ context: usage.context, rateLimits: [], changed: ['promptCache'] })
  expect(await texts(late)).not.toContain('in memory')
  await clock.advance(50 * 60_000)
  expect(await texts(late)).toContain('"10m"')
  // Below 250k tokens, /compact costs more than it brings.
  expect(await texts(late)).not.toContain('/compact first')
  Object.assign(kept, { recacheTokens: 300_000 })
  await $.session.measure({ context: usage.context, rateLimits: [], changed: ['promptCache'] })
  expect(await texts(late)).toContain('/compact first')
  Object.assign(kept, { recacheTokens: 240_000 })
  Object.assign(kept, { isWarm: false })
  Reflect.deleteProperty(kept, 'expiresAt')
  await clock.advance(30 * 60_000)
  expect(await texts(late)).toContain('"240k"')
  expect(await texts(late)).toContain('sent again next')
  Reflect.deleteProperty(usage, 'promptCache')
  await $.session.measure({ context: usage.context, rateLimits: [], changed: ['promptCache'] })
  expect(await texts(late)).not.toContain('sent again next')
  await late.unmount()
})

test('a survey keeps the place above the prompt', async ($, on) => {
  on('ui.render', ($, e) => {
    const { Text } = $.ui.resolve(e)

    return <Text>engine</Text>
  })
  const ui = await $.ui.mount({ ...BAND, props: { ...BAND.props, hasSurvey: true }, surface: 'desktop' })
  expect(JSON.stringify(await ui.drawn())).not.toContain('"saved"')
  await ui.unmount()
})
