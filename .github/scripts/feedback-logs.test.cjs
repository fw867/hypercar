const test = require('node:test')
const assert = require('node:assert/strict')
const { remind } = require('./feedback-logs.cjs')
const { readFileSync } = require('node:fs')
const { resolve } = require('node:path')

const cn = '**环境**\n- HyperCar：718\n- 车机：Audi\n**日志**：请优先上传 .txt 日志'
const en = '**Environment**\n- HyperCar: 718\n- Head unit: Audi\n**Logs**: Attach .txt'
const comments = []
async function run(body, state = 'open') {
  await remind({
    get: async () => ({data: {body, state}}),
    listComments: async () => ({data: comments}),
    createComment: async ({body}) => comments.push({body, user: {login: 'github-actions[bot]'}})
  }, {})
}

test('only a missing-log app report gets a single reminder', async () => {
  await run('HyperCar feature request')
  await run(cn, 'closed')
  for (const log of ['[log.txt](https://github.com/user-attachments/files/1/log.txt)',
    'https://example.org/a.zip?x=1', '18:09:28.944  RTSP#1 TXQ', 'ATTEMPT#1 source=manual']) {
    await run(cn + '\n' + log)
  }
  comments.push({body: '18:09:28.944  RTSP#1 TXQ'})
  await run(cn)
  assert.equal(comments.length, 1)
  comments.length = 0
  await run(cn)
  await run(cn)
  assert.equal(comments.length, 1)
  assert.match(comments.pop().body, /请优先/)
  await run(en)
  assert.match(comments.pop().body, /Please attach/)
  for (const extra of ['https://github.com/user-attachments/files/123/photo.png', '===== HyperCar startup / observed =====']) {
    await run(cn + '\n' + extra)
    assert.match(comments.pop().body, /请优先/)
  }
})

test('both languages and compact templates request one TXT upload and trigger the reminder', async () => {
  for (const dir of ['values', 'values-b+zh+Hans']) {
    const xml = readFileSync(resolve(__dirname, '../../app/src/main/res', dir, 'phone_strings.xml'), 'utf8')
    const templates = [...xml.matchAll(/name="phone_feedback_(?:compact_)?body">"(.+?)"<\/string>/g)]
    assert.equal(templates.length, 2)
    for (const [, raw] of templates) {
      const body = raw.replaceAll('\\n', '\n')
      // #633: text and attachments entered inside a prefilled HTML comment disappear on GitHub.
      assert.doesNotMatch(body, /(?:&lt;|<)!--/)
      assert.match(body, /\*\*(现象|Issue)\*\*\n[^\n]+/)
      assert.match(body, /连接前|before connecting/)
      assert.equal(body.match(/\*\*(日志|Logs)\*\*/g)?.length, 1)
      assert.match(body, /HyperCar.*\.txt|\.txt.*HyperCar/)
      await run(body)
      assert.equal(comments.length, 1)
      comments.length = 0
    }
  }
})
