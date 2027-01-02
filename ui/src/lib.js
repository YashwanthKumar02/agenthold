export async function api(path, method = 'GET', body, headers) {
  // Spring sets this cookie and expects it back as a header on every change.
  const csrf = document.cookie.match(/XSRF-TOKEN=([^;]+)/)?.[1]
  const response = await fetch(path, {
    method,
    headers: method === 'GET' ? {} : { 'X-XSRF-TOKEN': csrf ?? '', 'Content-Type': 'application/json', ...headers },
    body: body && JSON.stringify(body),
  })
  if (response.status === 401) {
    // Signs in and comes back to the same address, so a link from an alert still works.
    location.reload()
    throw new Error('Signing in again')
  }
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}))
    throw new Error(problem.detail ?? `The server answered ${response.status}`)
  }
  return response
}

export const json = async (path) => (await api(path)).json()

const currencyFormat = (currency) => new Intl.NumberFormat(undefined, { style: 'currency', currency })
export const minorUnitsIn = (currency) => 10 ** currencyFormat(currency).resolvedOptions().maximumFractionDigits
export const money = (minorUnits, currency) => currencyFormat(currency).format(minorUnits / minorUnitsIn(currency))

export const minor = (value, currency) => Math.round(Number(value) * minorUnitsIn(currency))
export const time = (value) => new Date(value).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })
