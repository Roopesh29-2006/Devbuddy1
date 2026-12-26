import type { Opened, Packet, Piece } from '../types'

const PIECE = /^\/\/ \[(full|skeleton|outline|signature|stub)\] (.+?):(\d+)-(\d+) (.+?)(?: - (.+))?$/
const PLACE = /^\/\/ (\S.*?): (\S+:\d+(?:, .+)?)$/
const OTHERS = /^\/\/ Not sent, but may matter too/

/** Reads the text that `compile_context` answered: the panel shows what Claude really got. */
export function readPacket(text: string, isHelper: boolean): Packet | null {
  const budget = /^- Budget: (\d+)\/(\d+) tokens \(whole files: (\d+)/m.exec(text)
  if (!budget) return null
  const pieces: Piece[] = []
  const others: string[] = []
  let chars = 0
  let isInOthers = false
  const close = () => {
    const last = pieces[pieces.length - 1]
    if (last) last.tokens = Math.round(chars / 4)
    chars = 0
  }
  for (const line of text.split('\n')) {
    const piece = PIECE.exec(line)
    if (piece) {
      close()
      const [, how = '', file = '', from = '', to = '', name = '', why = ''] = piece
      pieces.push({ how, file, lines: from === to ? from : `${from}-${to}`, name, why, tokens: 0 })
    } else if (OTHERS.test(line)) {
      close()
      isInOthers = true
    } else if (isInOthers) {
      const place = PLACE.exec(line)
      if (place) others.push(`${place[1]}: ${(place[2] ?? '').replace(/:\d+/g, '')}`)
    } else {
      chars += line.length + 1
    }
  }
  if (!isInOthers) close()
  return {
    task: /^- Task: (.*)$/m.exec(text)?.[1] ?? '',
    used: Number(budget[1]),
    budget: Number(budget[2]),
    whole: Number(budget[3]),
    pieces,
    others,
    isHelper,
  }
}

const slashes = (path: string): string => path.replace(/\\/g, '/').toLowerCase()

/** How much of a file that Claude opens was already in its packets. */
export function howMuchWasSent(path: string, packets: readonly Packet[]): Opened {
  const full = slashes(path)
  const isIt = (file: string) => full === slashes(file) || full.endsWith(`/${slashes(file)}`)
  const pieces = packets.flatMap(p => p.pieces).filter(p => isIt(p.file))
  const isNamed = packets.some(p => p.others.some(o => isIt(o.slice(0, o.lastIndexOf(': ')))))
  const had = pieces.some(p => p.how === 'full') ? 'full' : pieces.length > 0 ? 'part' : isNamed ? 'named' : 'no'
  return { file: pieces[0]?.file ?? path.split(/[\\/]/).slice(-2).join('/'), had }
}

/** Tokens of command output that CTXbuddy shortened in one project since a moment. */
export function readSavings(log: string, cwd: string, since: number): { before: number; after: number } {
  const root = slashes(cwd)
  let before = 0
  let after = 0
  for (const line of log.split('\n')) {
    try {
      const s = JSON.parse(line) as { at: string; cwd: string; before: number; after: number }
      const dir = slashes(s.cwd)
      if (Date.parse(s.at) < since || !(dir === root || dir.startsWith(`${root}/`))) continue
      before += s.before
      after += s.after
    } catch {
      // The first line of a cut log, or the empty one at its end.
    }
  }
  return { before, after }
}

/** 12345 is 12.3k, 1200000 is 1.2M. */
export function short(n: number): string {
  if (n < 1000) return String(Math.round(n))
  if (n < 999_500) return `${(n / 1000).toFixed(n < 99_950 ? 1 : 0)}k`
  return `${Number((n / 1_000_000).toFixed(2))}M`
}

export const percentSaved = (before: number, after: number): number =>
  before > 0 ? Math.max(0, Math.round((1 - after / before) * 100)) : 0
