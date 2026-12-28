// Run with node --test examples/deepsearching/tests/host-compat.test.cjs.
// Exercise the shipped entry point, planner, task and summary with local bridge doubles.
const { test } = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");
const dist = path.resolve(__dirname, "../dist") + path.sep;

const hostClass = "com.ai.assistance.operit.api.chat.EnhancedAIService$DeepSearchUsage";
const plan = JSON.stringify({
  tasks: [{ id: "alpha", name: "Alpha", instruction: "Check", dependencies: [] }],
  finalSummaryInstruction: "Summarize",
});
const replies = [plan, "task-answer", "summary-answer"];

async function run(host, { enabled = true, failAt, locale = "zh-CN" } = {}) {
  const effect = {
    writes: [], streams: [], opened: [], reads: [], released: [],
    services: 0, registered: 0, unregistered: 0, finishes: 0, starts: 0, legacy: 0,
  };
  const active = new Map();
  const collector = {
    openChild(id) {
      assert(!active.has(id));
      const index = effect.opened.length;
      effect.opened.push(id);
      active.set(id, index);
      return {
        async callSuspend(method, options) {
          assert.equal(method, "sendMessage");
          assert.equal(options.chatId, id);
          if (index === 0) assert.match(options.chatHistory[0].content, /test-question/);
          if (index === 2) assert.match(options.message, /task-answer/);
          return {
            async callSuspend(name, sink) {
              assert.equal(name, "collect");
              if (index === failAt) throw new Error("synthetic stream error");
              sink.emit(replies[index]);
            },
          };
        },
      };
    },
    collectChild(id) {
      assert(active.has(id));
      effect.reads.push([60, -1, 60][active.get(id)]);
    },
    finish() { effect.finishes++; },
  };
  const methods = {
    setInputProcessingState() {},
    setCurrentTurnTokenCounts() { effect.legacy++; },
  };
  if (host === "current") {
    methods.beginDeepSearchUsage = () => { effect.starts++; return collector; };
  }
  // The JS bridge can return a callable for an unknown member. It fails only on invocation.
  const parent = host === "missing" ? methods : new Proxy(methods, {
    get(object, name) {
      return object[name] ?? (() => {
        effect.starts++;
        throw new Error("method '" + name + "' not found on EnhancedAIService");
      });
    },
  });
  const api = {
    getChatInstance() { effect.services++; return parent; },
    releaseChatInstance(id) { assert(active.delete(id)); effect.released.push(id); },
  };
  const registry = {
    register() { effect.registered++; },
    unregister() { effect.unregistered++; },
  };
  const preferences = {
    getFeatureToggleBlocking() { return enabled; },
    setFeatureToggleBlocking(_context, _key, value) { effect.writes.push(value); enabled = value; },
  };
  const operit = {
    api: { chat: { EnhancedAIService: api } },
    core: { config: { SystemPromptConfig: {} }, chat: { plugins: {} } },
    plugins: { toolpkg: { ToolPkgMessageProcessingCancellationRegistry: registry } },
    data: { preferences: { ApiPreferences: preferences } },
  };
  global.Java = {
    kotlin: { Unit: {} }, com: { ai: { assistance: { operit } } },
    type: () => class { constructor(kind, content) { this.content = content; } },
    newInstance: () => ({}), proxy: (_, handle) => handle, getApplicationContext: () => ({}),
    classExists: name => name === hostClass && ["current", "broken"].includes(host),
  };
  global.getLang = () => locale;
  global.sendIntermediateResult = ({ chunk }) => effect.streams.push(chunk);
  for (const moduleId of Object.keys(require.cache)) {
    if (moduleId.startsWith(dist)) delete require.cache[moduleId];
  }
  const { onMessageProcessing, onInputMenuToggle } = require("../dist/main.js");
  const [menu] = onInputMenuToggle({ eventPayload: { action: "create" } });
  const request = { messageContent: "test-question", chatId: "test-chat", maxTokens: 2000, tokenUsageThreshold: 0.8 };
  const probe = await onMessageProcessing({ eventPayload: { ...request, probeOnly: true } });
  const before = { starts: effect.starts, registrations: effect.registered, writes: effect.writes.length };
  // ToolPkg chooses the stream at probe time. It does not re-enter regular chat on an empty reply.
  const result = probe.matched
    ? await onMessageProcessing({ eventPayload: { ...request, probeOnly: false, executionId: "turn" } })
    : null;
  assert.deepEqual(before, { starts: 0, registrations: 0, writes: 0 });
  assert.equal(active.size, 0);
  assert.deepEqual(effect.released, effect.opened);
  assert.equal(effect.registered, effect.unregistered);
  assert.equal(effect.legacy, 0);
  return { effect, probe, result, menu };
}

for (const host of ["missing", "proxy"]) {
  test("old host declines before taking the message: " + host, async () => {
    const { effect, probe, menu } = await run(host);
    assert.equal(probe.matched, false);
    assert.match(menu.description, /更新应用/);
    assert.equal(effect.services + effect.registered + effect.starts, 0);
    assert.deepEqual(effect.writes, []);
    assert.deepEqual(effect.streams, []);
  });
}
test("a disabled switch does not start the collector", async () => {
  const { effect, probe } = await run("current", { enabled: false });
  assert.equal(probe.matched, false);
  assert.equal(effect.starts + effect.services + effect.registered, 0);
  assert.deepEqual(effect.writes, []);
});
test("current host imports planner, task and summary once before release", async () => {
  const { effect, result, menu } = await run("current");
  assert.match(menu.description, /计划模式/);
  assert.equal(result.matched, true);
  assert.equal(result.text, effect.streams.join(""));
  assert.equal(effect.streams.filter(part => part === "summary-answer").length, 1);
  assert.deepEqual(effect.reads, [60, -1, 60]);
  assert.equal(new Set(effect.opened).size, 3);
  assert.equal(effect.registered, 1);
  assert.equal(effect.starts, 1);
  assert.equal(effect.finishes, 1);
  assert.deepEqual(effect.writes, [false]);
});
test("failed planner stream releases its child and returns a visible error", async () => {
  const { effect, result } = await run("current", { failAt: 0 });
  assert.equal(result.matched, true);
  assert.match(result.text, /<error>/);
  assert.equal(effect.released.length, 1);
  assert.equal(effect.finishes, 1);
});
test("advertised class with a throwing method must not swallow the turn", async () => {
  const { effect, result } = await run("broken");
  assert.equal(effect.starts, 1);
  assert.deepEqual(effect.writes, []);
  assert.deepEqual(effect.opened, []);
  assert.equal(result.matched, true);
  assert.match(result.text, /深度搜索未能启动/);
});
