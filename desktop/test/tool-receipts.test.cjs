const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createSharedServer } = require('../src/server.cjs');
const { generate } = require('../src/model.cjs');

function completion(delta, finish_reason) {
  const chunk = { choices: [{ delta, finish_reason }] };
  return new Response('data: ' + JSON.stringify(chunk) + '\n\ndata: [DONE]\n\n');
}

function callTools(...calls) {
  return completion({ tool_calls: calls.map((call, index) => {
    const [name, args = {}] = Array.isArray(call) ? call : [call];
    return { index, id: 'id-' + name, type: 'function', function: { name, arguments: JSON.stringify(args) } };
  }) }, 'tool_calls');
}

async function session(t, replies, execute) {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'operit-tool-receipts-'));
  const requests = [];
  let app;
  async function stop() {
    if (app?.server.listening) {
      const closed = new Promise(resolve => app.server.close(resolve));
      app.server.closeAllConnections();
      await closed;
    }
  }
  t.after(async () => { await stop(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  async function start() {
    await stop();
    app = createSharedServer({ dataDir, tools: { definitions: [], execute },
      generate: args => generate({ ...args, fetchImpl: async (_url, options) => {
        requests.push(JSON.parse(options.body).messages);
        assert.ok(replies.length, 'unexpected provider request');
        return replies.shift();
      } })
    });
    await new Promise(resolve => app.server.listen(0, '127.0.0.1', resolve));
  }
  await start();
  Object.assign(app.store.state.config, { endpoint: 'https://test.invalid', apiKey: 'synthetic', model: 'test', tools: true });
  const chat = app.store.create({});
  async function request(suffix, options = {}) {
    const endpoint = 'http://127.0.0.1:' + app.server.address().port + '/api/web/chats/' + chat.id + '/messages' + suffix;
    const response = await fetch(endpoint, { ...options,
      headers: { Authorization: 'Bearer ' + app.store.state.token, 'Content-Type': 'application/json' } });
    assert.equal(response.status, 200);
    return response;
  }
  const send = async (message, returnToolStatus = false) => (await request('/stream', {
    method: 'POST', body: JSON.stringify({ message, return_tool_status: returnToolStatus })
  })).text();
  const history = async () => (await (await request('')).json()).messages;
  return { requests, send, history, restart: start, abort: () => app.busy.get(chat.id).abort() };
}

test('a completed tool survives a later provider failure and service restart', async t => {
  let writes = 0;
  const client = await session(t, [callTools('count'), new Response(null, { status: 503 }), completion({ content: 'ok' }, 'stop')],
    async () => ({ serial: ++writes }));
  const failed = await client.send('count once');
  assert.match(failed, /event: error/);
  assert.doesNotMatch(failed, /event: assistant_done/);
  await client.restart();
  const [user, interrupted] = await client.history();
  assert.equal(user.content_raw, 'count once');
  assert.equal(interrupted.sender, 'assistant');
  assert.equal(interrupted.streaming, false);
  assert.match(interrupted.error, /503/);
  assert.match(interrupted.content_raw, /id-count.*已收到工具回执/);
  assert.match(await client.send('read the receipt'), /event: assistant_done/);
  const history = client.requests[2].slice(1);
  assert.deepEqual(history.map(m => m.role), ['user', 'assistant', 'tool', 'user']);
  assert.deepEqual(history[1].tool_calls.map(call => call.id), ['id-count']);
  assert.equal(history[2].tool_call_id, 'id-count');
  assert.deepEqual(JSON.parse(history[2].content), { serial: 1 });
  assert.equal(history[3].content, 'read the receipt');
  assert.equal(writes, 1);
});

test('an image observation follows every tool reply in its batch and survives the next turn once', async t => {
  const image = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+yWZkAAAAASUVORK5CYII=';
  const executed = [];
  const client = await session(t, [callTools('picture', 'count'), completion({ content: 'done' }, 'stop'), completion({ content: 'ok' }, 'stop')],
    async name => { executed.push(name); return name === 'picture' ? { image, origin_x: 10 } : { serial: 1 }; });
  assert.match(await client.send('observe and count'), /event: assistant_done/);
  const batch = client.requests[1].slice(2);
  assert.deepEqual(batch.map(m => m.role), ['assistant', 'tool', 'tool', 'user']);
  assert.deepEqual(batch[0].tool_calls.map(call => call.id), ['id-picture', 'id-count']);
  assert.deepEqual(batch.slice(1, 3).map(m => m.tool_call_id), ['id-picture', 'id-count']);
  const pictureReceipt = JSON.parse(batch[1].content);
  assert.equal(pictureReceipt.origin_x, 10);
  assert.equal(pictureReceipt.image, undefined);
  assert.deepEqual(JSON.parse(batch[2].content), { serial: 1 });
  assert.deepEqual(batch[3].content.filter(p => p.type === 'image_url').map(p => p.image_url.url), [image]);
  await client.restart();
  assert.match(await client.send('next turn'), /event: assistant_done/);
  assert.deepEqual(client.requests[2].slice(2), [...batch, { role: 'assistant', content: 'done' }, { role: 'user', content: 'next turn' }]);
  assert.deepEqual(executed, ['picture', 'count']);
});

test('a provider failure before any action leaves only the user turns after restart', async t => {
  let executions = 0;
  const client = await session(t, [new Response(null, { status: 503 }), completion({ content: 'ok' }, 'stop')],
    async () => ({ serial: ++executions }));
  const failed = await client.send('first turn');
  assert.match(failed, /event: error/);
  assert.doesNotMatch(failed, /event: assistant_done/);
  await client.restart();
  const interrupted = (await client.history()).at(-1);
  assert.equal(interrupted.streaming, false);
  assert.match(interrupted.error, /503/);
  assert.equal(interrupted.content_raw, '');
  assert.match(await client.send('try again'), /event: assistant_done/);
  assert.deepEqual(client.requests[1].slice(1), [{ role: 'user', content: 'first turn' }, { role: 'user', content: 'try again' }]);
  assert.equal(executions, 0);
});

test('a repeated screenshot refers to its original capture without duplicating the image', async t => {
  let captures = 0;
  const client = await session(t, [callTools('screen'), callTools('screen'), completion({ content: 'done' }, 'stop')],
    async () => ({ image: 'data:image/png;base64,AQID', serial: ++captures }));
  const stream = await client.send('look', true);
  assert.match(stream, /event: assistant_done/);
  assert.match(stream, /id-screen.*已收到工具回执/);
  const visible = (await client.history()).at(-1);
  assert.deepEqual(visible.content_raw.match(/id-screen/g), ['id-screen']);
  assert.doesNotMatch(visible.content_raw, /base64/);
  const history = client.requests[2];
  const observations = history.filter(m => Array.isArray(m.content));
  assert.equal(observations.length, 1);
  assert.match(observations[0].content[0].text, /id-screen/);
  const receipts = history.filter(m => m.role === 'tool').map(m => JSON.parse(m.content));
  assert.deepEqual(receipts.map(r => r.screenshot), ['attached', 'previously_attached']);
  assert.equal(receipts[1].source_tool_call_id, 'id-screen');
  assert.deepEqual(receipts.map(r => r.serial), [1, 1]);
  assert.equal(captures, 1);
});

test('aborting during the first tool preserves its receipt without running its sibling', async t => {
  const executed = [];
  const client = await session(t, [callTools('one', 'two'), completion({ content: 'ok' }, 'stop')],
    async name => { executed.push(name); client.abort(); return { completed: name }; });
  assert.match(await client.send('two actions'), /event: error/);
  await client.restart();
  assert.match(await client.send('what happened?'), /event: assistant_done/);
  const history = client.requests[1].slice(1);
  assert.deepEqual(executed, ['one']);
  assert.deepEqual(history.map(m => m.role), ['user', 'assistant', 'tool', 'user']);
  assert.deepEqual(history[1].tool_calls.map(call => call.id), ['id-one']);
  assert.equal(history[2].tool_call_id, 'id-one');
  assert.deepEqual(JSON.parse(history[2].content), { completed: 'one' });
});

test('a repeated call across model rounds reuses its result until a new user turn', async t => {
  let writes = 0;
  const count = ['count', { amount: 5, unit: 'items' }];
  const reordered = ['count', { unit: 'items', amount: 5 }];
  const client = await session(t, [callTools(count), callTools(reordered), completion({ content: 'first' }, 'stop'),
    callTools(count), completion({ content: 'second' }, 'stop')], async () => ({ serial: ++writes }));
  assert.match(await client.send('first count'), /event: assistant_done/);
  assert.equal(writes, 1);
  function lastResult(messages) {
    const reply = messages.at(-1);
    assert.equal(reply.tool_call_id, 'id-count');
    return JSON.parse(reply.content);
  }
  assert.deepEqual(lastResult(client.requests[1]), { serial: 1 });
  assert.deepEqual(lastResult(client.requests[2]), { serial: 1 });
  assert.match(await client.send('count again'), /event: assistant_done/);
  assert.deepEqual(lastResult(client.requests[4]), { serial: 2 });
  assert.equal(writes, 2);
});

test('two entries with the same ID in one batch are reported as a conflict', async t => {
  let writes = 0;
  const client = await session(t, [callTools('count', 'count'), completion({ content: 'unexpected' }, 'stop')],
    async () => ({ serial: ++writes }));
  const stream = await client.send('duplicate IDs');
  assert.match(stream, /event: error/);
  assert.match(stream, /重复|冲突|duplicate|conflict/i);
  assert.doesNotMatch(stream, /event: assistant_done/);
  assert.equal(writes, 0);
  assert.equal(client.requests.length, 1);
});

test('changing arguments under a completed call ID reports a conflict and keeps the actual receipt', async t => {
  const inputs = [];
  const client = await session(t, [callTools(['count', { amount: 3 }]), callTools(['count', { amount: 9 }]),
    completion({ content: 'ok' }, 'stop')], async (_name, args) => { inputs.push(args); return { counted: args.amount }; });
  const stream = await client.send('conflicting arguments');
  assert.match(stream, /event: error/);
  assert.match(stream, /冲突|conflict/i);
  assert.doesNotMatch(stream, /event: assistant_done/);
  assert.deepEqual(inputs, [{ amount: 3 }]);
  await client.restart();
  assert.match(await client.send('check receipt'), /event: assistant_done/);
  const receipts = client.requests[2].filter(m => m.tool_call_id === 'id-count');
  assert.deepEqual(receipts.map(m => JSON.parse(m.content)), [{ counted: 3 }]);
});
