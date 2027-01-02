// Does what a person does in the demo: opens the alert email, follows its link, signs in and approves.
const { chromium } = require('playwright-core')

const check = (ok, what) => {
  if (!ok) throw new Error(`Expected ${what}`)
  console.log(`Seen: ${what}`)
}

;(async () => {
  const inbox = 'http://localhost:8025/api/v1'
  const { messages } = await (await fetch(`${inbox}/messages`)).json()
  const alert = messages.find((m) => m.Subject.includes('order-1042'))
  const { Text } = await (await fetch(`${inbox}/message/${alert.ID}`)).json()
  const link = Text.match(/http:\/\/localhost:8080\/\?hold=[0-9a-f-]+/)[0]
  check(Text.includes('The lamp arrived broken'), 'the reason in the email')

  const browser = await chromium.launch({ channel: 'chrome' })
  const page = await browser.newPage({ viewport: { width: 1000, height: 1100 } })
  page.setDefaultTimeout(20_000)
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
  try {
    await page.goto(link)
    await page.fill('#username', 'asha')
    await page.fill('#password', 'dev-only')
    await page.click('#kc-login')
    await page.waitForSelector('li.linked')
    check(page.url().includes(link.split('?')[1]), 'the same link after signing in')
    check((await page.textContent('li.linked')).includes('The lamp arrived broken'), 'the reason on the page')
    await page.waitForSelector('text=Nothing earlier on order-1042')
    await page.screenshot({ path: 'waiting.png', fullPage: true })
    await page.click('li.linked >> text=Approve')
    await page.waitForSelector('text=was approved. asha decided')
    await page.waitForSelector('.history >> text=approved: refund on order-1042')
    await page.click('text=Check for edits')
    await page.waitForSelector('text=None were edited or removed')
    const [file] = await Promise.all([page.waitForEvent('download'), page.click('text=Download')])
    const csv = require('fs').readFileSync(await file.path(), 'utf8')
    check(csv.includes('"asha","APPROVED","2500.00","INR"'), 'the decision in the downloaded file')
    // Rules too: open the demo's budget, try its rules and save them.
    await page.click('text=Manage')
    await page.click('text=Try on the last')
    await page.waitForSelector('text=would have allowed all 2 past requests')
    await page.click('text=Save rules')
    await page.waitForSelector('text=Rules saved')
    check((await page.locator('text=Nothing is saved yet').count()) === 0, 'no leftover trial after saving')
    await page.waitForSelector('.history >> text=refund, at most INR 5,000.00 at once, at most INR 8,000.00 in 24 hours >> nth=1')
    check(errors.length === 0, `no errors on the page ${errors}`)
  } finally {
    await page.screenshot({ path: 'approved.png', fullPage: true })
    await browser.close()
  }
})().catch((e) => {
  console.error(e.message)
  process.exit(1)
})
