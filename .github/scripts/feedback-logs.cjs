const marker = '<!-- hypercar-feedback-logs-v1 -->'

function template(body) {
  if (!/^- HyperCar[：:]/m.test(body)) return false
  return (body.includes('**环境**') && body.includes('**日志**') && body.includes('- 车机：')) ||
    (body.includes('**Environment**') && body.includes('**Logs**') && body.includes('- Head unit:'))
}

function hasLogs(body) {
  // The instructions themselves mention .txt and the clipboard.
  return /https?:\/\/[^\s)<>]+\.(?:txt|log|zip|7z|gz|rar)(?=[?#)\s>]|$)/i.test(body) ||
    /\b\d{2}:\d{2}:\d{2}\.\d{3}\s+\S|PIPELINE#\d+:|CARWITH-START:|ATTEMPT#\d+\s/.test(body)
}

async function remind(issues, params) {
  const { data: issue } = await issues.get(params)
  const body = issue.body || ''
  if (issue.state !== 'open' || issue.pull_request || !template(body) || hasLogs(body)) return
  // On reruns, skip busy discussions rather than replying on incomplete history.
  const { data: comments } = await issues.listComments({ ...params, per_page: 100 })
  if (comments.length >= 100 || comments.some(({body = '', user}) =>
    hasLogs(body || '') || (user?.login === 'github-actions[bot]' && body?.includes(marker)))) return
  const message = body.includes('**环境**')
    ? '暂未检测到日志。请优先将「下载/HyperCar」中最新的 `hypercar-log-*.txt` 作为附件补到本帖，方便定位问题。若还没有日志，请在「诊断」中开启记录，复现问题后再导出。无法上传时，请粘贴反馈时复制的日志摘要。若尚未描述现象，也请补充操作步骤和出错时间。提交前请遮盖隐私信息，无需重复开帖。'
    : 'No log was detected. Please attach the latest `hypercar-log-*.txt` from Downloads/HyperCar here. If needed, enable logging in Diagnostics, reproduce the issue and export the log. If uploads fail, paste the copied log excerpt. Please include the steps and time of failure and redact private information.'
  await issues.createComment({ ...params, body: marker + '\n' + message })
}

module.exports = { remind }
