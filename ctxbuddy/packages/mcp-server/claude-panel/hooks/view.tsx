import type { ElementTable, RenderElement, RenderSurface } from 'claude-code'

import type { Limit, Opened, Packet, Totals } from '../types'
import { FIVE_HOURS, WEEK, WORTH_COMPACT, isMemoryNews, memory, pace, resets, share, tokens } from './numbers'
import { percentSaved, short } from './packet'

export type Look = {
  ui: ElementTable
  surface: RenderSurface
  now: number
  /** Whether the line has room for what is left of each limit too. */
  isWide: boolean
}

/** Mid-tones: each has at least 3:1 contrast on the light and on the dark theme. */
const COLOR = { used: '#4c8df6', saved: '#2ea36a', limit: '#8f7ae5', low: '#c9772b', out: '#e5484d' }
const LIT = { used: '#7fb0ff', saved: '#4fcf90' }
const CLEAR = '#00000000'

type Part = 'used' | 'saved' | 'left'
type Row = readonly [label: string, value: string]

const limitColor = (used: number): string => (used >= 90 ? COLOR.out : used >= 75 ? COLOR.low : COLOR.limit)

/** The chat's window as one bar: used, saved by CTX, and the rest. */
export function bar({ ui, surface }: Look, t: Totals, height: number): RenderElement {
  const { Box } = ui
  const s = share(t)
  const tall = surface === 'terminal' ? 1 : height
  const empty = surface === 'terminal' ? 'userMessageBackground' : 'promptBorder'
  const piece = (part: 'used' | 'saved', width: number) => (
    <Box
      width={`${width}%`}
      height={tall}
      flexShrink={0}
      backgroundColor={COLOR[part]}
      hover={{ scope: part, backgroundColor: LIT[part] }}
    />
  )
  const line = (
    <Box width="100%" height={tall} columnGap={surface === 'terminal' ? 0 : 0.25}>
      {s.usedWidth > 0 && piece('used', s.usedWidth)}
      {s.savedWidth > 0 && piece('saved', s.savedWidth)}
      <Box flexGrow={1} height={tall} backgroundColor={empty} hover={{ scope: 'left', backgroundColor: 'inactive' }} />
    </Box>
  )
  return round({ ui, surface }, '100%', line)
}

/** Only a Box with a border has round corners, so an unseen border makes a bar's ends round. */
function round({ ui, surface }: Pick<Look, 'ui' | 'surface'>, width: string, line: RenderElement): RenderElement {
  const { Box } = ui
  return (
    <Box width={width} borderStyle={surface === 'terminal' ? undefined : 'round'} borderColor={surface === 'terminal' ? undefined : CLEAR} padding={0} overflow="hidden">
      {line}
    </Box>
  )
}

/** A card that floats above what the pointer is on. Only the desktop app draws one. */
function card({ ui, surface }: Look, title: string, rows: readonly Row[], notes: readonly string[]): RenderElement | false {
  if (surface !== 'desktop') return false
  const { Box, Text } = ui
  return (
    <Box position="absolute" bottom={3} left={0} display="none" hover={{ display: 'flex' }} flexDirection="column">
      <Box flexDirection="column" gap="xs" width={38}>
        <Text weight="semibold">{title}</Text>
        {rows.map(([label, value]) => (
          <Box justifyContent="space-between" gap="md">
            <Text dimColor wrap="truncate-end">
              {label}
            </Text>
            <Text tabular wrap="truncate-end">
              {value}
            </Text>
          </Box>
        ))}
        {notes.map(note => (
          <Text size="caption" dimColor>
            {note}
          </Text>
        ))}
      </Box>
    </Box>
  )
}

/** A tile lights up under the pointer, together with its part of the bar. */
function tile(look: Look, scope: string, inside: RenderElement, details: RenderElement | false): RenderElement {
  const { Box } = look.ui
  if (look.surface === 'terminal') {
    return (
      <Box key={scope} hover={{ scope, backgroundColor: 'userMessageBackgroundHover' }}>
        {inside}
      </Box>
    )
  }
  return (
    <Box
      key={scope}
      borderStyle="round"
      borderColor={CLEAR}
      hover={{ scope, borderColor: 'promptBorder', backgroundColor: 'userMessageBackgroundHover' }}
      paddingX={0.5}
      paddingY={0}
      flexShrink={0}
    >
      {inside}
      {details}
    </Box>
  )
}

function number(look: Look, part: Part, label: string, value: string, details: RenderElement | false): RenderElement {
  const { Box, Text } = look.ui
  const isTerminal = look.surface === 'terminal'
  return tile(
    look,
    part,
    <Box alignItems="center" gap={isTerminal ? 1 : 0.6}>
      <Box
        width={1}
        height={isTerminal ? 1 : 0.4}
        flexShrink={0}
        backgroundColor={part === 'left' ? (isTerminal ? 'userMessageBackground' : 'promptBorder') : COLOR[part]}
      />
      <Text size="footnote" weight="semibold" tabular>
        {value}
      </Text>
      <Text size="caption" dimColor hover={{ scope: part, dimColor: false }}>
        {label}
      </Text>
    </Box>,
    details,
  )
}

export function usedTile(look: Look, t: Totals): RenderElement {
  const s = share(t)
  const rows: Row[] = []
  if (s.used !== null) rows.push(['In the chat now', `${tokens(s.used)} of ${tokens(t.window)}`])
  if (t.usd !== null) rows.push(['Whole chat at API prices', `about $${t.usd.toFixed(2)}`])
  return number(
    look,
    'used',
    'used',
    tokens(s.used),
    card(look, 'Tokens used', rows, [s.used === null ? 'The number comes with the first answer.' : 'Claude reads these again for every answer.']),
  )
}

export function savedTile(look: Look, t: Totals, last: Packet | undefined): RenderElement {
  const s = share(t)
  const rows: Row[] = []
  if (t.packets > 0) rows.push([`Code, ${t.packets} ${t.packets === 1 ? 'packet' : 'packets'}`, `${short(t.used)} instead of ${short(t.whole)}`])
  if (t.outputBefore > 0) rows.push(['Command output', `${short(t.outputAfter)} instead of ${short(t.outputBefore)}`])
  if (last) rows.push(['Last packet', `${last.pieces.length} ${last.pieces.length === 1 ? 'piece' : 'pieces'}, ${short(last.used)}`])
  return number(
    look,
    'saved',
    'saved',
    tokens(s.saved),
    card(look, 'Tokens saved by CTX', rows, [
      s.saved > 0
        ? 'Whole chat, compared with sending the same files whole and the output in full.'
        : 'Nothing yet. CTX saves when Claude asks it for code, or when a command prints a lot.',
    ]),
  )
}

export function leftTile(look: Look, t: Totals): RenderElement {
  const s = share(t)
  const rows: Row[] = []
  if (s.left !== null) rows.push(['Free in this chat', `${tokens(s.left)} of ${tokens(t.window)}`])
  if (s.left !== null && s.saved > 0) rows.push(['Of that, thanks to CTX', tokens(Math.min(s.left, s.saved))])
  return number(
    look,
    'left',
    'left',
    tokens(s.left),
    card(look, 'Tokens left', rows, [t.shortensAt === null ? '' : `At ${short(t.shortensAt)} used, Claude shortens the older part of the chat.`].filter(Boolean)),
  )
}

/** Shown shortly before Claude forgets a large chat, and after that, until the next message. */
export function memoryTile(look: Look, t: Totals): RenderElement | false {
  const m = memory(t, look.now)
  if (m === null || !isMemoryNews(t, look.now)) return false
  const { Box, Text } = look.ui
  const details = m.isOver
    ? card(look, 'This chat was idle too long', [['Next message sends again', m.again]], ['Something new? A new chat is cheaper.', 'The same topic? Go on: it costs this only once.'])
    : card(look, 'Claude still has this chat in memory', [['For', m.left], ['Sent again after that', m.again]], [
        'A message before then costs much less.',
        ...(t.sentAgain >= WORTH_COMPACT ? ['Going away for longer? /compact first, and the next message sends much less.'] : []),
      ])
  return tile(
    look,
    'memory',
    <Box alignItems="center" gap={look.surface === 'terminal' ? 1 : 0.6}>
      <Text size="footnote" weight="semibold" tabular color="warning">
        {m.isOver ? m.again : m.left}
      </Text>
      <Text size="caption" dimColor hover={{ scope: 'memory', dimColor: false }}>
        {m.isOver ? 'sent again next' : 'left in memory'}
      </Text>
    </Box>,
    details,
  )
}

/** A ring that moves from the last value to the new one. */
export function ring(l: Limit, size: number): string {
  const color = limitColor(l.used)
  const circle = 'cx="20" cy="20" r="16" fill="none" stroke-width="7"'
  const arc =
    l.used > 0
      ? `<circle class="a" ${circle} stroke="${color}" stroke-linecap="round" pathLength="100" stroke-dasharray="100" stroke-dashoffset="${100 - l.used}" transform="rotate(-90 20 20)"/>`
      : ''
  return (
    `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 40 40">` +
    `<style>@media (prefers-reduced-motion: no-preference){.a{animation:m .6s cubic-bezier(.23,1,.32,1)}}` +
    `@keyframes m{from{stroke-dashoffset:${100 - l.was}}}</style>` +
    `<circle ${circle} stroke="#808080" stroke-opacity=".28"/>${arc}</svg>`
  )
}

function gauge(look: Look, l: Limit, name: string, size: number): RenderElement {
  const { Box } = look.ui
  if ('Svg' in look.ui) {
    const { Svg } = look.ui
    return <Svg source={ring(l, size)} alt={`${name}: ${l.used}% used, ${100 - l.used}% left`} width={size} height={size} />
  }
  return (
    <Box width={6} height={1} backgroundColor="userMessageBackground">
      <Box width={`${l.used}%`} height={1} backgroundColor={limitColor(l.used)} />
    </Box>
  )
}

const WINDOWS = {
  fiveHour: { name: 'Claude 5-hour limit', label: '5h', length: FIVE_HOURS },
  week: { name: 'Claude weekly limit', label: 'week', length: WEEK },
} as const

export function limitTile(look: Look, t: Totals, which: 'fiveHour' | 'week'): RenderElement | false {
  const l = t[which]
  if (l === null) return false
  const { Box, Text } = look.ui
  const { name, label, length } = WINDOWS[which]
  const reset = resets(l, look.now)
  const speed = pace(l, length, t.at, look.now)
  const rows: Row[] = [
    ['Used', `${l.used}%`],
    ['Left', `${100 - l.used}%`],
  ]
  return tile(
    look,
    which,
    <Box alignItems="center" gap={look.surface === 'terminal' ? 1 : 0.6}>
      {gauge(look, l, name, 16)}
      <Text size="caption" dimColor hover={{ scope: which, dimColor: false }}>
        {label}
      </Text>
      <Text size="footnote" weight="semibold" tabular>
        {l.used}%
      </Text>
      <Text size="caption" dimColor hover={{ scope: which, dimColor: false }}>
        used{look.isWide ? `, ${100 - l.used}% left` : ''}
      </Text>
    </Box>,
    card(
      look,
      name,
      rows,
      [reset === '' ? '' : `${reset[0]?.toUpperCase()}${reset.slice(1)}.`, speed?.text ?? '', 'The same as in Claude\'s usage box: all your chats together.'].filter(Boolean),
    ),
  )
}

const HAD: Record<Opened['had'], string> = {
  full: 'CTX had sent the part it picked',
  part: 'CTX had sent only first lines',
  named: 'CTX had named it',
  no: 'CTX had missed it',
}
const HOW: Record<string, string> = {
  full: 'all of it',
  skeleton: 'shortened',
  outline: 'outline',
  signature: 'first line',
  stub: 'name only',
}

/** The unfolded part shows the newest things only, so that it stays small. */
const MOST = 4

/** The unfolded part of the card: one line for each thing. */
export function details(look: Look, t: Totals, list: readonly Packet[], files: readonly Opened[]): RenderElement {
  const { Box, Text } = look.ui
  const last = list[list.length - 1]
  const line = (left: string, right: string, isWarning = false) => (
    <Box justifyContent="space-between" gap="md">
      <Text size="caption" wrap="truncate-end">
        {left}
      </Text>
      <Text size="caption" dimColor={!isWarning} color={isWarning ? 'warning' : undefined} wrap="truncate-end">
        {right}
      </Text>
    </Box>
  )
  const limitLine = (which: 'fiveHour' | 'week') => {
    const l = t[which]
    if (l === null) return false
    const speed = pace(l, WINDOWS[which].length, t.at, look.now)
    const reset = resets(l, look.now)
    return line([WINDOWS[which].name, reset].filter(Boolean).join(', '), speed?.text ?? '', speed?.isShort)
  }
  const saving = (label: string, before: number, after: number) =>
    line(label, `${short(after)} instead of ${short(before)}, ${percentSaved(before, after)}% less`)
  const m = memory(t, look.now)
  const more = (all: number) => all > MOST && line(`and ${all - MOST} more`, '')

  return (
    <Box flexDirection="column" width="100%" paddingX={look.surface === 'terminal' ? 0 : 0.75}>
      {limitLine('fiveHour')}
      {limitLine('week')}
      {m && line(m.isOver ? 'Idle too long: Claude no longer has this chat in memory' : `Claude keeps this chat in memory for ${m.left}`, m.isOver ? `the next message sends ${m.again} again` : `after that a message sends ${m.again} again`, m.isOver)}
      {t.usd !== null && line('Cost of this chat at API prices', `about $${t.usd.toFixed(2)}, not a bill`)}
      {t.packets > 0 && saving('Code from CTX, whole chat', t.whole, t.used)}
      {t.outputBefore > 0 && saving('Command output, whole chat', t.outputBefore, t.outputAfter)}
      {!last && line('No code from CTX in this chat yet', 'comes when Claude calls compile_context')}
      {last && (
        <Text size="caption" weight="semibold" wrap="truncate-end">
          Last packet: {last.task}
        </Text>
      )}
      {last?.pieces.slice(0, MOST).map(p => line(`${p.name}, ${p.file}:${p.lines}`, [HOW[p.how] ?? p.how, p.why].filter(Boolean).join(', ')))}
      {last && more(last.pieces.length)}
      {files.slice(-MOST).map(o => line(`Claude opened ${o.file}`, HAD[o.had], o.had === 'no'))}
      {more(files.length)}
    </Box>
  )
}
