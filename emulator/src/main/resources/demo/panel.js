const api = '/demo/api'
const byId = id => document.getElementById(id)
const modes = byId('modes')
const modeInputs = [...modes.querySelectorAll('input')]
const searchInput = byId('operation-id')
const replay = byId('replay')
const refresh = byId('refresh')
const stateLabels = {
  ACCEPTED: 'В работе',
  COMPLETED: 'Выполнена',
  REJECTED: 'Отклонена',
  FAILED: 'Ошибка исполнения'
}
const resultLabels = { MATCHED: 'Комплектна', SHORTAGE: 'Недостача', SURPLUS: 'Излишек' }
const receiptLabels = {
  ACCEPTED: 'Принята',
  REJECTED: 'Отклонена',
  REPLAY: 'Повтор приёма',
  PAYLOAD_CONFLICT: 'Конфликт вводных'
}
let openedId
let activeSearch

async function request(path, options) {
  const response = await fetch(api + path, { cache: 'no-store', ...options })
  if (!response.ok) {
    const error = await response.json().catch(() => null)
    throw new Error(error?.message ?? 'Не удалось получить ответ эмулятора.')
  }
  return response.status === 204 ? undefined : response.json()
}

function status(id, text, isError = false) {
  const element = byId(id)
  element.textContent = text
  element.classList.toggle('error', isError)
}

function writeModes(values) {
  for (const input of modeInputs) input.checked = values[input.name]
}

async function loadModes() {
  writeModes(await request('/modes'))
  modes.disabled = false
}

modes.addEventListener('change', async event => {
  const values = Object.fromEntries(modeInputs.map(input => [input.name, input.checked]))
  const restoreFocus = document.activeElement === event.target
  modes.disabled = true
  status('mode-status', 'Сохранение…')
  try {
    await request('/modes', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json', 'X-Emulator-Demo': '1' },
      body: JSON.stringify(values)
    })
    status('mode-status', 'Режимы сохранены.')
  } catch (error) {
    event.target.checked = !event.target.checked
    status('mode-status', error.message, true)
  } finally {
    modes.disabled = false
    if (restoreFocus && document.activeElement === document.body) event.target.focus()
  }
})

function writeFields(id, fields) {
  byId(id).replaceChildren(...fields.map(([label, value]) => {
    const field = document.createElement('div')
    const name = document.createElement('dt')
    const data = document.createElement('dd')
    name.textContent = label
    data.append(value ?? '—')
    field.append(name, data)
    return field
  }))
}

function time(value) {
  if (!value) return '—'
  const element = document.createElement('time')
  element.dateTime = value
  element.textContent = value.replace('T', ' ').replace(/(?:\.\d+)?Z$/, '')
  return element
}

function row(values) {
  const item = document.createElement('tr')
  for (const value of values) item.insertCell().append(value)
  return item
}

function renderOperation({ snapshot, executionCount, executedAt, receipts, notification }) {
  const { operationId, inputs, state, result, failure, stateVersion, occurredAt } = snapshot
  const fields = [
    ['ID операции', operationId], ['Состояние', stateLabels[state]], ['Версия', stateVersion],
    ['Склад', inputs.warehouseCode], ['Партия', inputs.batchCode],
    ['Ожидалось', inputs.expectedQuantity], ['Фактически', inputs.actualQuantity],
    ['Изменение состояния (UTC)', time(occurredAt)], ['Исполнений', executionCount],
    ['Время исполнения (UTC)', time(executedAt)]
  ]
  if (result) fields.push(['Результат', `${resultLabels[result.kind]} · разница ${result.differenceQuantity}`])
  if (failure) fields.push(['Причина', failure.message])
  writeFields('operation-fields', fields)

  const deliveryState = notification?.startedAt ? 'Отправляется'
    : notification?.nextAttemptAt ? 'Запланирована'
    : notification?.stopReason === 'DELIVERED' ? 'Доставлена'
    : notification ? 'Остановлена' : 'Ожидает результата'
  const deliveryFields = [['Состояние', deliveryState]]
  if (notification) {
    deliveryFields.push(
      ['Попыток в текущей серии', notification.attemptsStarted],
      ['Последний исход', notification.lastOutcome],
      ['Следующая попытка (UTC)', time(notification.nextAttemptAt)]
    )
    if (notification.stopReason && notification.stopReason !== 'DELIVERED') {
      deliveryFields.push(['Причина остановки', notification.stopReason])
    }
  }
  writeFields('notification-fields', deliveryFields)
  byId('receipts').replaceChildren(...receipts.map(receipt =>
    row([receipt.attemptId, time(receipt.receivedAt), receiptLabels[receipt.outcome]])))
  replay.disabled = state === 'ACCEPTED'
  byId('operation').hidden = false
}

async function loadOperation(id, focus = false) {
  activeSearch?.abort()
  const controller = new AbortController()
  activeSearch = controller
  if (focus) {
    openedId = undefined
    byId('operation').hidden = true
    status('replay-status', '')
  }
  status('search-status', 'Загрузка…')
  try {
    const operation = await request(`/operations/${encodeURIComponent(id)}`, { signal: controller.signal })
    if (controller.signal.aborted) return
    openedId = id
    renderOperation(operation)
    status('search-status', '')
    if (focus) byId('operation-title').focus()
  } catch (error) {
    if (!controller.signal.aborted) status('search-status', error.message, true)
  }
}

async function loadRecent() {
  refresh.disabled = true
  try {
    const items = await request('/operations')
    byId('recent-table').hidden = items.length === 0
    byId('recent').replaceChildren(...items.map(item => {
      const link = document.createElement('a')
      link.href = '#operation-title'
      link.textContent = item.operationId
      link.addEventListener('click', event => {
        event.preventDefault()
        searchInput.value = item.operationId
        loadOperation(item.operationId, true)
      })
      return row([link, item.inputs.batchCode, stateLabels[item.state], time(item.occurredAt)])
    }))
    status('recent-status', items.length === 0 ? 'Пока нет операций.' : '')
  } catch (error) {
    status('recent-status', error.message, true)
  } finally {
    refresh.disabled = false
  }
}

byId('search-form').addEventListener('submit', event => {
  event.preventDefault()
  loadOperation(searchInput.value.trim(), true)
})

refresh.addEventListener('click', () => {
  loadRecent()
  if (openedId) loadOperation(openedId)
})

replay.addEventListener('click', async () => {
  const id = openedId
  replay.disabled = true
  status('replay-status', 'Постановка в очередь…')
  try {
    await request(`/operations/${id}/replay`, { method: 'POST', headers: { 'X-Emulator-Demo': '1' } })
    if (openedId !== id) return
    status('replay-status', 'Повторная доставка поставлена в очередь.')
    await loadOperation(id)
  } catch (error) {
    if (openedId === id) status('replay-status', error.message, true)
  } finally {
    if (openedId === id) replay.disabled = false
  }
})

loadModes().catch(error => status('mode-status', error.message, true))
loadRecent()
