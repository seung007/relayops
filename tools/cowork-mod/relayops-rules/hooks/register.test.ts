import { expect, test } from 'claude-code/testing'

const BASH = 'mcp__remote-devices__device_bash'

test('저장 검문: 규칙 없이 결정 장부에 쓰면 막고, 규칙을 붙인 뒤에는 통과', async ($, on) => {
  const seen: string[] = []
  on('tool.call', (_, e) => {
    seen.push(String((e as { command?: string }).command ?? ''))
    return { result: {} }
  })

  const write = { tool: BASH, command: "cd $HOME/mnt/channel-ops-ax && sed -i 's/a/b/' docs/DECISIONS.md" } as const
  const first = await $.tool.call(write)
  expect(first.deny ?? '').toContain('저장 검문')
  expect(first.deny ?? '').toContain('설계 결정 규칙')

  const second = await $.tool.call(write)
  expect(second.deny).toBeUndefined()
  expect(seen.some((c) => c.includes('rules-check.mjs file') && c.includes('"docs/DECISIONS.md"'))).toBe(true)
})

test('읽기만 하는 명령은 검문하지 않음', async ($, on) => {
  on('tool.call', () => ({ result: {} }))
  const read = await $.tool.call({ tool: BASH, command: 'cd $HOME/mnt/channel-ops-ax && grep -n MVP docs/DECISIONS.md 2>/dev/null' })
  expect(read.deny).toBeUndefined()
})

test('단어 주입: 설계 단어가 있으면 규칙 전문과 과거 실수 줄을 문맥으로 붙임', async ($, on) => {
  let context: readonly string[] = []
  on('prompt.submit', (_, e) => {
    context = e.context ?? []
    return { text: e.text, context: e.context }
  })
  await $.prompt.submit({ text: '재구매 상황으로 MVP 흐름 설계해줘', wait: false, origin: { kind: 'composer' } })
  const joined = context.join('\n')
  expect(joined).toContain('# 설계 결정 규칙')
  expect(joined).toContain('과거 실수 기록')
})

test('보관 문서: 평소엔 읽기를 막고 전체 검색은 건너뛰게, "옛 기록"을 물으면 통과', async ($, on) => {
  const seen: string[] = []
  on('tool.call', (_, e) => {
    seen.push(String((e as { command?: string }).command ?? ''))
    return { result: {} }
  })
  on('prompt.submit', (_, e) => ({ text: e.text }))
  const readArchive = { tool: BASH, command: 'cd $HOME/mnt/channel-ops-ax && head -20 docs/archive/CRM_CONTEXT.md' } as const
  await $.prompt.submit({ text: '다음 설계 이어서 하자', wait: false, origin: { kind: 'composer' } })
  expect((await $.tool.call(readArchive)).deny ?? '').toContain('보관 문서')
  await $.tool.call({ tool: BASH, command: 'cd $HOME/mnt/channel-ops-ax && grep -rn MVP docs' })
  expect(seen.some((c) => c.includes('grep --exclude-dir=archive -rn MVP'))).toBe(true)
  await $.prompt.submit({ text: '옛 기록에서 왜 바꿨나 보여줘', wait: false, origin: { kind: 'composer' } })
  expect((await $.tool.call(readArchive)).deny).toBeUndefined()
})

test('관계없는 요청에는 아무것도 붙이지 않음', async ($, on) => {
  let context: readonly string[] | undefined
  on('prompt.submit', (_, e) => {
    context = e.context
    return { text: e.text }
  })
  await $.prompt.submit({ text: '점심 뭐 먹지', wait: false, origin: { kind: 'composer' } })
  expect(context === undefined || context.length === 0).toBe(true)
})

test('교정 신호: 교정 말에는 등급 안내를 붙이고, 실수 기록 전에는 다음 요청에서 누락을 알림', async ($, on) => {
  let context: readonly string[] = []
  on('prompt.submit', (_, e) => {
    context = e.context ?? []
    return { text: e.text, context: e.context }
  })
  await $.prompt.submit({ text: '"없음" 이 말이 모호한 것 같은데 누가?', wait: false, origin: { kind: 'composer' } })
  expect(context.join('\n')).toContain('교정 신호 2등급')
  await $.prompt.submit({ text: '다음 진행해', wait: false, origin: { kind: 'composer' } })
  expect(context.join('\n')).toContain('실수 기록 누락')
})
