// What happened to one payment, in words. The operator desk and the payments page both show it.
import { $, clock, el, entryRows, money, pill, total, when } from './common.js';

export const capital = text => text[0].toUpperCase() + text.slice(1);

export const REASONS = { INSUFFICIENT_FUNDS: 'Not enough money', ACCOUNT_CLOSED: 'The account is closed', NOT_RECEIVED: 'The bank never received it', OPERATOR: 'By an operator',
  AC01: 'AC01, no such account', TM01: 'TM01, arrived too late', NARR: 'NARR, rejected by the bank' };

const OPERATOR_ACTIONS = { RETRY_DELIVERY: 'Sent again by', CLEAR: 'Marked as paid by', REVERSE: 'Refunded by', REVIEW_CONFLICT: 'Reviewed by' };
const NO_ANSWER = ['warn', 'no answer'];
const TOO_LARGE = ['warn', 'the answer was too large to read'];
const DELIVERIES = { DELIVERED: ['', 'the bank confirmed it'], HTTP_ERROR: ['warn', 'the bank answered with an error'], CONNECTION_ERROR: ['warn', 'the bank could not be reached'], TOO_LARGE: TOO_LARGE, TIMEOUT: NO_ANSWER };
const ENQUIRIES = { ANSWERED: ['', 'it answered'], NOT_RECEIVED: ['warn', 'it has not received the payment'], INVALID_ANSWER: ['warn', 'its answer made no sense'], HTTP_ERROR: ['warn', 'it answered with an error'], CONNECTION_ERROR: ['warn', 'it could not be reached'], TOO_LARGE: TOO_LARGE, TIMEOUT: NO_ANSWER };
const REPORTS = { ACSC: 'The bank says it is paid', RJCT: 'The bank says it is rejected', PDNG: 'The bank is still deciding' };

function describe(event, payment) {
  const amount = money(payment.amount, payment.currency);
  switch (event.kind) {
    case 'STATE': return {
      ACCEPTED: ['', 'Accepted', `${amount} left ${payment.payer} and is held in transit.`],
      ROUTED: ['', 'Routed', 'The bank has the payment.'],
      UNKNOWN: ['warn', 'Unknown', 'Not failed: the bank may have paid it.'],
      CLEARED: ['', 'Cleared', `${amount} is now owed to the bank that paid it.`],
      SETTLED: ['', 'Settled', `${amount} was paid to that bank with the rest of its settlement cycle.`],
      REVERSED: ['', 'Reversed', `${amount} went back to ${payment.payer}, as a new ledger entry.`],
      COMPLETED: ['', 'Completed', `${amount} moved to ${payment.payee}.`],
      REJECTED: ['', 'Rejected', 'No money moved.'],
    }[event.what];
    case 'DELIVERY': { const [tone, text] = DELIVERIES[event.what]; return [tone, 'Sent to the bank', capital(text) + '.']; }
    case 'ENQUIRY': { const [tone, text] = ENQUIRIES[event.what]; return [tone, 'Asked the bank', capital(text) + '.']; }
    case 'REPORT': return event.outcome === 'CONFLICT'
      ? ['bad', REPORTS[event.what], event.detail ? 'Settle did not use it: ' + event.detail + '.' : 'Settle did not use it.']
      : ['', REPORTS[event.what] ?? 'The bank reported', event.outcome === 'IGNORED' ? 'Nothing left to do.' : null];
    case 'OPERATOR': return ['', `${OPERATOR_ACTIONS[event.what]} ${event.operator}`, event.detail];
  }
}

/** Repeated sends and questions become one line with a count. */
function condensed(events) {
  const lines = new Map();
  events.forEach((event, i) => {
    const key = ['DELIVERY', 'ENQUIRY'].includes(event.kind) ? event.kind + event.what : i;
    const line = lines.get(key);
    if (line) { line.count++; line.last = event.at; } else { lines.set(key, { event, count: 1 }); }
  });
  return [...lines.values()];
}

export function step(tone, title, text, time) {
  const li = el('li');
  const body = el('span');
  body.append(el('strong', '', title));
  if (text) body.append(el('span', 'muted', text));
  li.append(el('span', 'dot ' + tone), body, el('span', 'small muted', time));
  return li;
}

/** A payment as a row of a table with the columns made (or another time), payment, state, why or reference, and amount. */
export function paymentRow(payment, chosen, choose, at = payment.createdAt) {
  const row = el('tr');
  row.setAttribute('role', 'row');
  const name = el('button', 'link', `${payment.payer} to ${payment.payee}`);
  name.type = 'button';
  name.dataset.key = payment.id;
  name.setAttribute('aria-pressed', chosen);
  name.onclick = choose;
  const cells = [['when muted', when(at)], ['name', name], ['state', pill(el('span'), payment.state)],
    ['more muted', REASONS[payment.rejectionReason] ?? payment.rejectionReason ?? payment.reference], ['amount', money(payment.amount, payment.currency)]];
  cells.forEach(([kind, content]) => {
    const cell = el('td', kind);
    cell.setAttribute('role', 'cell'); // on a narrow screen it is not laid out as a table
    if (content != null) cell.append(content);
    row.append(cell);
  });
  return row;
}

/** The record of a payment as list items, the first one first. */
export function historySteps({ payment, events }) {
  return condensed(events).flatMap(({ event, count, last }) => {
    const text = describe(event, payment);
    if (!text) return []; // RECEIVED says nothing the next line does not
    const [tone, title, detail] = text;
    return [step(tone, count > 1 ? `${title} ${count} times` : title, last ? `${detail} Last at ${clock(last)}.` : detail, clock(event.at))];
  });
}

/** Debits and credits as posted, and for a payment to another bank what is still waiting on it. */
export function renderEntries(history) {
  const { payment, entries, settlementCycleId } = history;
  $('entries-section').hidden = entries.length === 0;
  const rows = entryRows(entries);
  const waiting = entries.flatMap(e => e.lines).filter(line => line.account === 'Payments in transit ' + payment.currency);
  if (waiting.length) {
    const left = el('tr', 'total');
    left.append(el('td', '', 'Still in transit'), el('td'),
      el('td', '', money(total(waiting.map(line => line.credit ?? '-' + line.debit)), payment.currency)));
    rows.push(left);
  }
  $('entries').replaceChildren(...rows);
  $('to-cycle').hidden = settlementCycleId == null;
  $('to-cycle').href = 'settlement.html#cycle-' + settlementCycleId;
}
