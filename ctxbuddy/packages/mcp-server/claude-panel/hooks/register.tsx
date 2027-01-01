import { atom, read, update } from 'claude-code'
import type { EngineInterface, Register } from 'claude-code'

import type { Totals } from '../types'
import { limit, readPlan } from './numbers'
import { howMuchWasSent, readPacket, readSavings } from './packet'
import { bar, details, leftTile, limitTile, memoryTile, savedTile, usedTile } from './view'

const NOTHING: Totals = {
  packets: 0,
  used: 0,
  whole: 0,
  outputBefore: 0,
  outputAfter: 0,
  usd: null,
  tokens: null,
  window: 0,
  modelWindow: 0,
  shortensAt: null,
  fiveHour: null,
  week: null,
  keptUntil: null,
  sentAgain: 0,
  at: 0,
}
const packets = atom({ plugin: 'ctx-panel', key: 'packets' } as const, [], { shape: 'packets-1' })
const opened = atom({ plugin: 'ctx-panel', key: 'opened' } as const, [], { shape: 'opened-1' })
const totals = atom({ plugin: 'ctx-panel', key: 'totals' } as const, NOTHING, { shape: 'totals-5' })
const now = atom({ plugin: 'ctx-panel', key: 'now' } as const, 0)
const isOpen = atom({ plugin: 'ctx-panel', key: 'isOpen' } as const, false)

/** The log of shortened outputs is read from its end. */
const LOG_BYTES = 1_000_000
/** In a long answer the card is counted again after a tool call, but not more often than this. */
const BETWEEN_COUNTS = 15_000
const MINUTE = 60_000
/** Claude never waits longer than this for the app's answer; a late one is used at the next count. */
const APP_WAIT = 1_000
/** How long an answer of the app counts, and how long it is left alone after it gave none. */
const APP_AGAIN = 5 * MINUTE

type Plan = NonNullable<ReturnType<typeof readPlan>>
let known: { plan: Plan; at: number } | null = null
let askAgainAt = 0

/** The limits as the desktop app has them now, or `null` in a terminal or an editor. */
async function askApp($: EngineInterface): Promise<Plan | null> {
  const at = await $.clock.now()
  if (at >= askAgainAt) {
    const ask = $.mcp
      .call('ccd_session_mgmt', 'get_usage')
      .then(r => readPlan(r.content.map(c => (c.type === 'text' ? c.text : '')).join('')))
      .catch(() => null)
      .then(plan => {
        if (plan) known = { plan, at }
        else askAgainAt = at + APP_AGAIN
      })
    await Promise.race([ask, $.clock.sleep(APP_WAIT)])
  }
  return known && at - known.at < APP_AGAIN ? known.plan : null
}

/** The numbers of the whole chat. The usable window takes longer to read and seldom changes: only with `isFull`. */
async function count($: EngineInterface, cwd: string, isFull = true): Promise<void> {
  const usage = await $.session.usage(isFull ? { breakdown: 'summary' } : undefined)
  const parts = usage.context.breakdown
  const own = await $.env.get('CTX_COMPILE_HOME')
  const user = (await $.env.get('USERPROFILE')) ?? (await $.env.get('HOME')) ?? ''
  const log = `${own ?? `${user}/.ctx-compile`}/savings.jsonl`
  const size = (await $.fs.stat(log).catch(() => null))?.size ?? 0
  const text = size > 0 ? await $.fs.read(log, { offset: Math.max(0, size - LOG_BYTES) }).catch(() => '') : ''
  const output = readSavings(text, cwd, usage.startedAt)
  // An answer in this chat knows the limits of that moment only. Other chats use them too, so the app is asked first.
  const plan = await askApp($)
  const at = await $.clock.now()
  const window = (kind: string) => usage.rateLimits.find(l => l.kind === kind)
  await update($, totals, t => ({
    ...t,
    outputBefore: output.before,
    outputAfter: output.after,
    usd: usage.cost?.usd ?? null,
    tokens: usage.context.tokens ?? null,
    ...(parts
      ? { window: parts.rawMaxTokens, shortensAt: parts.isAutoCompactEnabled ? (parts.autoCompactThreshold ?? null) : null }
      : t.modelWindow === usage.context.window
        ? {}
        : { window: usage.context.window, shortensAt: null }),
    modelWindow: usage.context.window,
    fiveHour: limit(t.fiveHour, plan ? plan.fiveHour : window('five_hour')),
    week: limit(t.week, plan ? plan.week : window('seven_day')),
    // Without an end time nothing is in memory: after a break that is the time it had, which is over.
    keptUntil: usage.promptCache?.expiresAt ?? (usage.promptCache ? t.keptUntil : null),
    sentAgain: usage.promptCache?.recacheTokens ?? usage.context.tokens ?? 0,
    at,
  }))
  await update($, now, () => at)
}

export const register: Register = on => {
  let cwd = ''
  let counted = 0

  on('session.start', async ($, e, next) => {
    cwd = e.cwd
    await count($, cwd).catch(() => undefined)
    // Up to version 0.1 the details were in a pane of their own, which may still be open.
    await $.ui.close({ id: 'ctx-panel' }).catch(() => undefined)
    // Between two answers the time until a reset counts down, and other chats use the limits.
    $.clock.every(MINUTE, () => void count($, cwd, false).catch(() => undefined))
    await $.command.register({
      name: 'ctx',
      description: 'Open or close the details in the CTXbuddy card above the message box',
    })

    return next(e)
  })

  on('command.run', { command: 'ctx' }, async $ => {
    await update($, isOpen, open => !open)

    return { text: (await read($, isOpen)) ? 'The details are open above the message box.' : 'The details are closed.' }
  })

  on('tool.call', { tool: /__compile_context$/ }, async ($, e, next) => {
    const ran = await next(e)
    const packet = readPacket(ran.text ?? '', e.agentId !== undefined)
    if (packet) {
      await update($, packets, list => [...list, packet].slice(-20))
      await update($, totals, t => ({
        ...t,
        packets: t.packets + 1,
        used: t.used + packet.used,
        whole: t.whole + packet.whole,
      }))
    }

    return ran
  })

  on('tool.call', { tool: 'Read' }, async ($, e, next) => {
    const ran = await next(e)
    const sent = await read($, packets)
    if (sent.length > 0 && !ran.deny && !ran.isError) {
      const one = howMuchWasSent(e.file_path, sent)
      await update($, opened, list => (list.some(o => o.file === one.file) ? list : [...list, one].slice(-30)))
    }

    return ran
  })

  on('tool.call', async ($, e, next) => {
    const ran = await next(e)
    const at = await $.clock.now()
    if (e.agentId === undefined && at - counted >= BETWEEN_COUNTS) {
      counted = at
      await count($, cwd, false).catch(() => undefined)
    }

    return ran
  })

  on('session.measure', async ($, e, next) => {
    await count($, cwd).catch(() => undefined)

    return next(e)
  })

  on('turn.complete', async ($, e, next) => {
    const done = await next(e)
    if (e.agentId === undefined) await count($, cwd).catch(() => undefined)

    return done
  })

  on('ui.render', { component: 'AbovePrompt' }, async ($, e, next) => {
    if (e.props.hasSurvey) return next(e)
    const list = await read($, packets)
    const files = await read($, opened)
    const isUnfolded = await read($, isOpen)
    const t = await read($, totals)
    const look = { ui: $.ui.resolve(e), surface: e.surface, now: await read($, now), isWide: e.props.bodyColumns >= 90 }
    const { Box, Button, Text } = look.ui
    const isTerminal = e.surface === 'terminal'

    // One line high: this row is on screen all the time.
    return (
      <Box
        borderStyle={isTerminal ? undefined : 'round'}
        borderColor={isTerminal ? undefined : 'promptBorder'}
        paddingX={isTerminal ? 0 : 0.5}
        paddingY={isTerminal ? 0 : 0.25}
        flexWrap="wrap"
        alignItems="center"
        columnGap={isTerminal ? 2 : 0.25}
        rowGap={0}
      >
        <Box flexGrow={1} flexShrink={1} minWidth={5} paddingX={isTerminal ? 0 : 0.5}>
          {bar(look, t, 0.3)}
        </Box>
        {usedTile(look, t)}
        {savedTile(look, t, list[list.length - 1])}
        {leftTile(look, t)}
        {memoryTile(look, t)}
        <Box alignItems="center" flexShrink={0} columnGap={isTerminal ? 2 : 0.25}>
          {(t.fiveHour || t.week) && (
            <Box paddingLeft={isTerminal ? 0 : 0.6}>
              <Text size="caption" dimColor>
                Claude
              </Text>
            </Box>
          )}
          {limitTile(look, t, 'fiveHour')}
          {limitTile(look, t, 'week')}
          <Button key="open" plain dimColor label={isUnfolded ? 'Hide' : 'Details'} onPress={() => void update($, isOpen, open => !open)} />
        </Box>
        {isUnfolded && details(look, t, list, files)}
      </Box>
    )
  })
}
