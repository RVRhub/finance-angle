import assert from 'node:assert/strict';
import test from 'node:test';
import { pathToFileURL } from 'node:url';

const { askFinance, readMoneySummary } = await import(pathToFileURL(process.argv[2]).href);
const origin = new URL(`http://127.0.0.1:${Number(process.argv[3])}`);
const env = { METAL_MAN_FINANCE_ASK_TOKEN: 'synthetic-rehearsal-owner' };

async function fetchBackend(url, options) {
    const target = new URL(url);
    assert.equal(target.origin, 'http://127.0.0.1:18080');
    const response = await fetch(new URL(target.pathname, origin), options);
    assert.equal(response.headers.get('Cache-Control'), 'no-store');
    return response;
}

test('existing bridge displays the backend comparison and forecast from PostgreSQL', async () => {
    const observed = await askFinance('What drove spending higher this month?', env, fetchBackend);
    assert.match(observed, /^Spending comparison +First window:/);
    assert.match(observed, /Difference • €20\.00 more recorded spending/);
    assert.match(observed, /Groceries had €20\.00 more/);
    assert.match(observed, /Imported bookings span \d{4}-\d{2}-\d{2} to \d{4}-\d{2}-\d{2}/);

    const question = 'Will I spend more this month than last month?';
    const rendered = await askFinance(question, env, async (url, options) => {
        const response = await fetchBackend(url, options);
        assert.equal(response.status, 200);
        const wireBody = await response.clone().text();
        assert.ok(Buffer.byteLength(wireBody) <= 8192);
        const answer = JSON.parse(wireBody);
        assert.deepEqual(Object.keys(answer).sort(), ['answer', 'currency', 'dataThrough', 'periods', 'stale']);
        assert.equal(answer.currency, 'EUR');
        assert.equal(answer.stale, false);
        assert.match(answer.dataThrough, /^\d{4}-\d{2}-\d{2}$/);
        assert.deepEqual(answer.periods.map(period => period.spending), [420, 770]);
        assert.match(answer.answer, new RegExp(`Observation cutoff: ${answer.dataThrough}`));
        assert.match(answer.answer, /\n\nCurrent observations: [^\n]+\n• Recorded spending: €420\.00\./);
        assert.match(answer.answer, /\n\nProjection\n• Projected recorded spending: €720\.00\./);
        return response;
    });
    assert.ok(rendered.length <= 3800);
    assert.doesNotMatch(rendered, /[\p{Cc}\p{Cf}]/u);
    assert.match(rendered, /Recorded spending: €420\.00.*Projection • Projected recorded spending: €720\.00/);
    assert.match(rendered, /Illustrative scenarios: €650\.00–€790\.00/);
    assert.match(rendered, /span both a decrease and an increase/);
    assert.match(rendered, /Import completeness is unknown/);

    assert.match(await askFinance('Forecast spending next month', env, fetchBackend), /^Specify a current-month/);
});

test('preserves the owner boundary, request validation, and legacy bridge behavior', async () => {
    const endpoint = 'http://127.0.0.1:18080/api/finance/ask';
    const headers = { authorization: `Bearer ${env.METAL_MAN_FINANCE_ASK_TOKEN}`, 'content-type': 'application/json' };
    const body = JSON.stringify({ question: 'Forecast spending for this month' });
    for (const token of ['Bearer synthetic-wrong-owner', undefined]) {
        const rejected = await fetchBackend(endpoint, {
            method: 'POST', headers: token ? { ...headers, authorization: token } : { 'content-type': 'application/json' }, body,
        });
        assert.equal(rejected.status, 401);
        assert.equal(rejected.headers.get('WWW-Authenticate'), 'Bearer');
    }
    const invalid = await fetchBackend(endpoint, { method: 'POST', headers, body: '{"question":" "}' });
    assert.equal(invalid.status, 400);
    const legacy = await fetchBackend(endpoint, {
        method: 'POST', headers, body: JSON.stringify({ question: 'Show spending' }),
    });
    assert.equal(legacy.status, 503);
    assert.match(await askFinance('Show spending', env, fetchBackend), /unavailable/);
    assert.match(await readMoneySummary(fetchBackend), /Spending: €420\.00/);
});
