const test = require('node:test');
const assert = require('node:assert/strict');
const {buildExtraInfoAttachmentTags} = require('../../examples/message_insert/dist/shared.js');

test('shipped memory update forwards version and change explanation to the native tool', async () => {
  const fs = require('node:fs');
  const vm = require('node:vm');
  let received, result;
  const context = {exports: {}, console, getCallerCardId: () => 'owner',
    Tools: {Memory: {update: async args => { received = args; return 'updated'; }}},
    complete: value => { result = value; }};
  vm.runInNewContext(fs.readFileSync(require.resolve('../../app/src/main/assets/packages/extended_memory_tools.js'), 'utf8'), context);
  await context.exports.update_memory({old_title: '早餐', expected_version: 2,
    change_reason: '原话是四点', change_kind: 'correction', content: '四点吃饭'});
  assert.equal(received.expectedVersion, 2);
  assert.equal(received.changeReason, '原话是四点');
  assert.equal(received.changeKind, 'correction');
  assert.equal(received.callerCardId, 'owner');
  assert.equal(result.success, true);
});

test('memory hook carries bounded old details and stable locators without chat-prefix collisions', async () => {
  const settings = {masterEnabled: true, injectMemory: true, injectTime: false, injectBattery: false,
    injectWeather: false, injectLocation: false, injectCurrentScreenApp: false, injectRecentAppUsage: false,
    injectScreenText: false, injectNotifications: false, memoryLimit: 100, allowRepeatedMemorySearch: false};
  global.Java = {getApplicationContext: () => ({getSharedPreferences: () => ({getString: () => JSON.stringify(settings)})}),
    type: name => {
      if (name === 'java.text.SimpleDateFormat') return class { format() { return '12:00 01/2026/12'; } };
      if (name === 'java.util.Date') return Date;
      if (name === 'java.util.Locale') return {getDefault: () => 'zh-CN'};
      throw new Error(`Unexpected Java class ${name}`);
    }};
  const calls = [];
  global.toolCall = async (name, parameters) => {
    calls.push({name, parameters});
    return {memories: Array.from({length: 100}, (_, i) => ({uuid: `record-${i}`, revision: 2,
      title: '早餐', content: '背景'.repeat(130) + '旧记录：四点绕路买肠粉，加了鸡蛋；非当前事实。' + '细节'.repeat(100),
      source: 'saved', tags: ['早餐'], createdAt: '2026-01-01'}))};
  };
  try {
    const [first] = await buildExtraInfoAttachmentTags('肠粉', 'same-prefix-first', {type: 'character_card', id: 'owner'});
    const [second] = await buildExtraInfoAttachmentTags('肠粉', 'same-prefix-second', {type: 'character_card', id: 'owner'});
    assert.ok(first.includes('四点绕路买肠粉，加了鸡蛋'));
    assert.ok(first.includes('get_memory_by_title uuid=record-0'));
    assert.ok(first.includes('history=true'));
    assert.ok(first.length < 5000);
    assert.ok(!first.includes('record-99'));
    assert.ok(second.includes('四点绕路买肠粉'));
    assert.equal(calls[0].parameters.snapshot_id, 'same-prefix-first');
    assert.equal(calls[1].parameters.snapshot_id, 'same-prefix-second');
    assert.equal(calls[0].parameters.automatic_recall, true);
    assert.equal(calls[0].parameters.caller_card_id, 'owner');
    assert.equal(calls[0].parameters.query, '肠粉');
  } finally { delete global.Java; delete global.toolCall; }
});
