// RelayOps 규칙 체계 Cowork mod (ADR-059). 규칙 원본은 저장소 .claude/rules/, 이 폴더의 rules-*.mjs는 생성 사본.
import type { Register } from 'claude-code'
import { DATA } from './rules-data.mjs'
import { archiveDenyReason, asksArchive, checkText, excludeArchiveFromGrep, feedbackGuide, feedbackSignals, findBodyIds, globToRegExp, isWriteCommand, matchRules, pastMistakeRows } from './rules-lib.mjs'

type Rule = { name: string; description: string; keywords: string[]; paths: string[]; body: string }

const RULES: Rule[] = DATA.rules
const DESIGN = RULES.find((r) => r.name === 'design-decisions')
const REINJECT = 15
const REPOS = ['channel-ops-ax', 'relayops-research']
const ALIASES: Record<string, string> = { 설계: 'design-decisions', 조사: 'research-labels', 책: 'book-build' }
const BASH = 'mcp__remote-devices__device_bash'
const COMMIT = 'mcp__remote-devices__device_commit_files'

let turn = 0
let correctedAt = -1
let sent: string[] = []
let archiveOk = false // 이번 요청 글이 보관 문서(docs/archive/)를 읽어 달라는 뜻인가
const injectedAt: Record<string, number> = {}
let pendingFeedback: { turn: number; words: string }[] = [] // 실수 기록(WORK_METHOD 1장)에 아직 안 남긴 교정

const inWindow = (name: string) => injectedAt[name] !== undefined && turn - injectedAt[name] < REINJECT
const ruleText = (r: Rule) => `[규칙: ${r.name}]\n${r.body}`

function showStatus($: { ui: { status: (t: string | undefined) => void } }) {
  const active = RULES.filter((r) => inWindow(r.name)).map((r) => r.name)
  $.ui.status(`규칙: 핵심${active.length ? ` + ${active.join(' + ')}` : ''}`)
}

/** 명령·경로에서 저장소 기준 문서 경로(저장소 이름/…)를 뽑는다. */
function docPaths(text: string, contextRepo: string): string[] {
  const t = text.replace(/\\/g, '/')
  const found = new Set<string>()
  const add = (raw: string) => {
    let p = raw.replace(/^["'`]|["'`]$/g, '').replace(/^.*?\/mnt\//, '').replace(/^\.\//, '')
    const repoAt = REPOS.map((r) => p.indexOf(`${r}/`)).find((i) => i >= 0)
    if (repoAt !== undefined && repoAt >= 0) p = p.slice(repoAt)
    else p = `${contextRepo}/${p}`
    found.add(p)
  }
  for (const m of t.matchAll(/["']([^"'\n]+\.(?:md|qmd))["']/g)) add(m[1] ?? '')
  for (const m of t.matchAll(/[^\s'"`;|&<>()]+\.(?:md|qmd)\b/g)) add(m[0])
  return [...found]
}

/** 이번 도구 호출이 사용자 PC의 문서에 쓰는지, 쓴다면 어느 문서인지. */
function writeTargets(e: Record<string, unknown>): string[] {
  if (e.tool === BASH) {
    const cmd = String(e.command ?? '')
    if (cmd.includes('rules-check.mjs')) return []
    const repo = cmd.includes('relayops-research') && !cmd.includes('channel-ops-ax') ? 'relayops-research' : 'channel-ops-ax'
    const redirect = /(>>?)\s*["']?[^\s"'|;&]+\.(?:md|qmd)/.test(cmd)
    const editor = /\b(sed\s+-i|perl\s+-i|tee|mv|cp)\b/.test(cmd)
    const script = /(write_text|\.write\(|writeFileSync|appendFileSync|open\([^)]*["'][wa])/.test(cmd)
    if (!redirect && !editor && !script) return []
    return docPaths(cmd, repo)
  }
  if (e.tool === COMMIT) {
    const files = (e.files as { devicePath?: string }[] | undefined) ?? []
    return files.map((f) => String(f.devicePath ?? '')).filter((p) => /\.(md|qmd)$/.test(p)).flatMap((p) => docPaths(`"${p}"`, 'channel-ops-ax'))
  }
  return []
}

const matchesRule = (target: string, r: Rule) => r.paths.some((g) => globToRegExp(g).test(target))

export const register: Register = (on) => {
  on('session.start', async ($, e, next) => {
    await $.command.register({ name: 'rules', description: '규칙 전문 불러오기: /rules 설계 | 조사 | 책 | 상태' })
    if (DATA.adversary?.body) {
      await $.agent.register({
        name: 'crm-adversary',
        description: DATA.adversary.description,
        prompt: `${DATA.adversary.body}\n\nCowork에서는 저장소가 사용자 PC에 있다. device_bash로 \`cd $HOME/mnt/channel-ops-ax && grep -n …\` 또는 \`sed -n …p\`만 써서 읽고, 쓰기 명령은 쓰지 않는다.`,
        tools: [BASH, 'Read', 'Grep', 'Glob']
      })
    }
    showStatus($)
    return next(e)
  })

  // 매 턴 핵심 규칙: 시스템 프롬프트 끝에 붙인다.
  on('prompt.compose', async ($, e, next) => {
    const r = await next(e)
    if (!DATA.core) return r
    return { sections: [...r.sections, { id: 'relayops-rules:core', text: DATA.core, scope: 'session' as const }] }
  })

  // 단어 주입: 모델만 보는 문맥으로 붙인다.
  on('prompt.submit', async ($, e, next) => {
    if (e.command) return next(e)
    if (e.origin?.kind !== 'plugin') {
      turn += 1
      archiveOk = asksArchive(e.text)
    }
    sent = []
    const hits = matchRules(e.text, RULES)
    const ctx: string[] = []
    // 교정 신호: 사용자가 보낸 글에만 본다(답 끝 검사가 보낸 글은 제외). 매번 넣고, 2등급 이상은 실수 기록을 고칠 때까지 기억한다.
    if (e.origin?.kind !== 'plugin') {
      const overdue = pendingFeedback.filter((p) => p.turn < turn)
      if (overdue.length) ctx.push(`[실수 기록 누락 — 앞 요청 ${overdue.length}건(걸린 말 ${overdue.map((p) => p.words).join(' / ')})의 교정이 docs/WORK_METHOD.md 1장에 아직 없음. 이번 답에서 먼저 기록]`)
      const fb = feedbackSignals(e.text)
      if (fb.level) ctx.push(feedbackGuide(fb, DATA.workMethod))
      if (fb.level >= 2) pendingFeedback = [...pendingFeedback, { turn, words: fb.hits.map((h: { word: string }) => h.word).join(', ') }].slice(-10)
    }
    let freshDesign = false
    for (const { rule, words } of hits) {
      if (!inWindow(rule.name)) {
        ctx.push(`[규칙: ${rule.name} — 걸린 단어 ${words.join(', ')}]\n${rule.body}`)
        injectedAt[rule.name] = turn
        if (rule.name === 'design-decisions') freshDesign = true
      } else {
        ctx.push(`[규칙: ${rule.name} 적용 중 — 전문은 ${turn - (injectedAt[rule.name] ?? turn)}번 앞 요청에 주입됨]`)
      }
    }
    if (freshDesign) {
      const rows = pastMistakeRows(DATA.workMethod, hits.flatMap((h: { words: string[] }) => h.words))
      if (rows) ctx.push(`[과거 실수 기록 — WORK_METHOD 1장 관련 줄. 보내기 전에 같은 실수인지 대조]\n${rows}`)
    }
    showStatus($)
    return ctx.length ? next({ ...e, context: [...(e.context ?? []), ...ctx] }) : next(e)
  })

  // 압축 뒤에는 전문을 다시 넣는다.
  on('session.compact', async ($, e, next) => {
    const r = await next(e)
    for (const k of Object.keys(injectedAt)) delete injectedAt[k]
    showStatus($)
    return r
  })

  // 저장 검문과 저장 뒤 검사.
  on('tool.call', async ($, e, next) => {
    if (e.tool === 'SendUserMessage') {
      sent.push(String((e as Record<string, unknown>).message ?? ''))
      return next(e)
    }
    // 보관 폴더 읽기 막기: 요청 글에 "옛 기록"·"왜 바꿨나" 같은 말이 없으면 docs/archive/를 읽지 않고, 전체 검색도 건너뛰게 한다.
    const cmd = e.tool === BASH ? String((e as Record<string, unknown>).command ?? '') : ''
    if (cmd) {
      const reason = archiveDenyReason(cmd, { asked: archiveOk, write: isWriteCommand(cmd) })
      if (reason) return { deny: reason }
    }
    const targets = writeTargets(e as Record<string, unknown>)
    if (targets.includes('channel-ops-ax/docs/WORK_METHOD.md')) pendingFeedback = []
    if (!targets.length) {
      const fixed = cmd && !archiveOk ? excludeArchiveFromGrep(cmd) : cmd
      return fixed !== cmd ? next({ ...e, command: fixed } as typeof e) : next(e)
    }
    const missing = RULES.filter((r) => targets.some((t) => matchesRule(t, r)) && !inWindow(r.name))
    if (missing.length) {
      for (const r of missing) injectedAt[r.name] = turn
      showStatus($)
      return {
        deny: `[relayops-rules] 저장 검문: ${missing.map((r) => r.name).join(', ')} 규칙을 이번 창에서 적용하지 않았음. 아래 규칙으로 쓸 내용을 확인·수정한 뒤 다시 저장.\n\n${missing.map(ruleText).join('\n\n')}`
      }
    }
    const ran = await next(e)
    if (ran.deny !== undefined || (ran as { isError?: boolean }).isError) return ran
    const rels = targets.map((t) => (t.startsWith('channel-ops-ax/') ? t.slice('channel-ops-ax/'.length) : `../${t}`))
    // 명령 글 안에 이름만 나온 문서는 건너뛰고, 실제로 있는 파일만 검사한다.
    const quoted = rels.map((p) => `"${p.replace(/"/g, '\\"')}"`).join(' ')
    const check = await $.tool.call({ tool: BASH, command: `cd "$HOME/mnt/channel-ops-ax" && test -f scripts/rules-check.mjs && for f in ${quoted}; do [ -f "$f" ] && node scripts/rules-check.mjs file "$f"; done; true` })
    const out = String((check as { text?: string }).text ?? '')
    if (!out.includes('[규칙 검사]') || !/\n- /.test(out)) return ran
    return { ...ran, context: [...(ran.context ?? []), `${out}\n위 문제를 고쳐 다시 저장하기 전에는 완료라고 보고하지 않음.`] }
  }).catch(($, e, next) => next(e))

  // 답 끝 검사.
  on('turn.complete', async ($, e, next) => {
    const r = await next(e)
    if (e.agentId || e.reason !== 'answer') return r
    const text = [e.answer, ...sent].join('\n')
    sent = []
    const problems: string[] = []
    const designWords = DESIGN ? matchRules(text, [DESIGN]) : []
    if (designWords.length && !inWindow('design-decisions')) problems.push(`답에 설계 단어(${(designWords[0]?.words ?? []).join(', ')})가 있는데 설계 결정 규칙이 이번 창에 없었음`)
    problems.push(...checkText(text, { designRule: DESIGN }))
    const ids = findBodyIds(text)
    if (ids.length) $.ui.toast(`규칙 알림: 본문에 내부 번호 ${[...new Set(ids.flatMap((x: { ids: string[] }) => x.ids))].slice(0, 5).join(', ')}`)
    if (problems.length && correctedAt !== turn) {
      correctedAt = turn
      const attach = DESIGN && !inWindow('design-decisions') ? `\n\n${ruleText(DESIGN)}` : ''
      if (DESIGN) injectedAt['design-decisions'] = turn
      showStatus($)
      await $.prompt.submit({
        text: `[relayops-rules 답 끝 검사]\n${problems.map((p) => `- ${p}`).join('\n')}\n방금 보낸 답을 핵심 규칙의 보내기 전 검사 5개와 아래 규칙으로 다시 검사해, 어긋난 부분만 고쳐 다시 보내기. 어긋난 곳이 없으면 "검사 통과"와 이유 한 줄만.${attach}`
      })
    }
    return r
  })

  on('command.run', { command: 'rules' }, async ($, e) => {
    const arg = e.args.trim()
    if (!arg || arg === '상태') {
      const lines = RULES.map((r) => `${r.name}: ${inWindow(r.name) ? `적용 중(${turn - (injectedAt[r.name] ?? turn)}번 앞)` : '안 붙음'}`)
      return { text: `규칙 상태 (지문 ${DATA.hash})\n핵심: 매 턴\n${lines.join('\n')}` }
    }
    const rule = RULES.find((r) => r.name === (ALIASES[arg] ?? arg))
    if (!rule) return { text: `없는 규칙: ${arg}. 설계 · 조사 · 책 중 하나` }
    await $.session.append({ message: { type: 'user', content: [{ type: 'text', text: ruleText(rule) }] } })
    injectedAt[rule.name] = turn
    showStatus($)
    return { text: `${rule.name} 규칙 전문을 붙였음` }
  })
}
