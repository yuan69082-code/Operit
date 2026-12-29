const test = require('node:test');
const assert = require('node:assert/strict');
const promote = require('../script/verified_release.cjs');
function fixture(options = {}) {
  const calls = [], outputs = {};
  let merged = Boolean(options.alreadyMerged);
  const pr = {head: {sha: options.head || 'head', repo: {full_name: options.repo || 'owner/repo'}},
    user: {login: 'owner'}, base: {ref: 'main'}, draft: Boolean(options.draft),
    state: 'open', merged, merge_commit_sha: 'merged'};
  return {calls, outputs, args: {
    context: {repo: {owner: 'owner', repo: 'repo'}, runNumber: 60},
    env: {CANDIDATE_SHA: 'candidate', TESTED_HEAD: 'head', TESTED_BASE: 'base', PR_NUMBER: '36'},
    manifest: {commit: 'candidate', version: '1.12.2-pc.1+60'},
    core: {setOutput: (k,v) => outputs[k] = v, notice: () => {}},
    github: {
      paginate: async () => options.releases || [],
      rest: {
        git: {
          getCommit: async ({commit_sha}) => ({data: {tree: {sha: commit_sha === 'merged' && options.treeChanged ? 'different' : 'tree'}}}),
          getRef: async () => ({data: {object: {sha: merged ? 'merged' : options.main || 'base'}}})
        },
        pulls: {
          get: async () => ({data: pr}),
          merge: async (data) => {calls.push(['merge', data]); if (options.mergeFails) throw Error('blocked'); merged = true; return {data: {merged: true, sha: 'merged'}};}
        },
        actions: {createWorkflowDispatch: async data => calls.push(['dispatch', data])},
        repos: {listReleases: () => {}}
      }
    }
  }};
}
test('verified candidate merges with head lease and publishes same artifacts', async () => {
  const f=fixture(); await promote(f.args);
  assert.equal(f.calls[0][1].sha, 'head');
  assert.equal(f.outputs.publish, 'true'); assert.equal(f.outputs.target, 'merged');
});
test('main advances: automatically build new candidate without merging old one', async () => {
  const f=fixture({main:'new-main'}); await promote(f.args);
  assert.deepEqual(f.calls.map(c=>c[0]), ['dispatch']);
  assert.equal(f.calls[0][1].inputs.pr_number,'36'); assert.equal(f.outputs.publish,undefined);
});
test('merge race produces different tree: rebuild actual main', async () => {
  const f=fixture({treeChanged:true}); await promote(f.args);
  assert.deepEqual(f.calls.map(c=>c[0]), ['merge','dispatch']);
  assert.equal(f.calls[1][1].inputs.pr_number,'0'); assert.equal(f.outputs.publish,undefined);
});
test('new PR head cannot use stale artifacts', async () => {
  const f=fixture({head:'new-head'}); await promote(f.args);
  assert.equal(f.calls.length,0); assert.equal(f.outputs.publish,undefined);
});
test('foreign and draft PRs never auto merge', async () => {
  for (const o of [{repo:'other/repo'},{draft:true}]) {
    const f=fixture(o); await assert.rejects(promote(f.args)); assert.equal(f.calls.length,0);
  }
});
test('wrong artifact identity stops before merge', async () => {
  const f=fixture(); f.args.manifest.commit='wrong';
  await assert.rejects(promote(f.args)); assert.equal(f.calls.length,0);
});
test('failed merge does not authorize publication', async () => {
  const f=fixture({mergeFails:true}); await assert.rejects(promote(f.args)); assert.equal(f.outputs.publish,undefined);
});
test('rerun after successful merge can finish publishing', async () => {
  const f=fixture({alreadyMerged:true}); await promote(f.args);
  assert.equal(f.calls.length,0); assert.equal(f.outputs.publish,'true');
});
test('already published version is idempotent', async () => {
  const f=fixture({alreadyMerged:true,releases:[{draft:false,tag_name:'shared-v1.12.2-pc.1+60'}]});
  await promote(f.args); assert.equal(f.outputs.publish,undefined);
});
test('older version schedules fresh main build instead of shipping outdated version code', async () => {
  const f=fixture({releases:[{draft:false,tag_name:'shared-v1.12.2-pc.1+61'}]});
  await promote(f.args); assert.equal(f.outputs.publish,undefined);
  assert.equal(f.calls.at(-1)[0],'dispatch');
});

function original447() {
  const f=fixture(), {github,env,context}=f.args, api=github.rest;
  const source='6cac2a2c123d79a83b96d4963df8eb899338b4c4', base='bf6552ec074aeb77ac338928828435f75ea7225a';
  const branch='ci/promote-verified-447', owner='yuan69082-code', url='https://github.com/yuan69082-code/Operit/releases/download/shared-v1.12.2-pc.1+447/';
  Object.assign(env,{TESTED_BASE:base,PROMOTE_447:'head',ORIGINALS_VERIFIED:'success',GITHUB_TRIGGERING_ACTOR:owner});
  Object.assign(context,{repo:{owner,repo:'Operit'},sha:'head',ref:'refs/heads/'+branch,actor:owner,eventName:'workflow_dispatch',runNumber:450});
  f.args.manifest.version='1.12.2-pc.1+450';
  f.pr={head:{ref:branch,sha:'head',repo:{full_name:owner+'/Operit'}},base:{ref:'main'},state:'open',user:{login:owner},merge_commit_sha:'candidate'};
  f.original={version:'1.12.2-pc.1+447',version_code:5300447,protocol:1,channel:'preview',commit:source,android:url+'app-debug.apk',windows:url+'operit-windows.zip'};
  f.head={parents:[{sha:source}],tree:{sha:'tree'}};
  f.base=base;
  api.pulls.get=async()=>({data:f.pr});
  api.git.getRef=async()=>({data:{object:{sha:f.calls.length?'merged':f.base}}});
  api.git.getCommit=async({commit_sha})=>({data:commit_sha==='head'?f.head:{parents:[{sha:base},{sha:'head'}],tree:{sha:commit_sha==='merged'&&f.race?'drift':'tree'}}});
  github.paginate=async()=>f.releases||[];
  return f;
}

test('447 requires owner dispatch on the exact reviewed head and preserves independent build identities',async t=>{
  const f=original447();
  t.mock.method(require('node:fs'),'readFileSync',path=>{assert.equal(path,'originals/windows/shared-release.json');return JSON.stringify(f.original);});
  await promote(f.args);
  assert.deepEqual(f.calls.map(x=>x[0]),['merge']);
  assert.deepEqual(f.outputs,{directory:'originals',publish:'true',target:'merged'});
  assert.equal(f.args.manifest.commit,'candidate');assert.equal(f.args.manifest.version,'1.12.2-pc.1+450');
});
test('normal PR trigger holds the transition and does not dispatch another build',async()=>{
  const f=original447();f.args.env.PROMOTE_447='';f.args.context.eventName='pull_request';
  await promote(f.args);assert.deepEqual(f.calls,[]);assert.deepEqual(f.outputs,{});
});
test('447 never accepts a stale head, altered original, unverified workflow, draft or newer deployment',async t=>{
  let f;
  t.mock.method(require('node:fs'),'readFileSync',()=>JSON.stringify(f.original));
  for (const change of [
    x=>{x.args.context.actor='other';}, x=>{x.args.env.GITHUB_TRIGGERING_ACTOR='other';},
    x=>{x.args.env.PROMOTE_447='wrong';}, x=>{x.args.env.ORIGINALS_VERIFIED='skipped';},
    x=>{x.args.env.PR_NUMBER='0';}, x=>{x.args.context.ref='refs/heads/main';}, x=>{x.pr.head.ref='other';},
    x=>{x.pr.merge_commit_sha='stale';}, x=>{x.head.tree.sha='other';}, x=>{x.head.parents[0].sha='old';},
    x=>{x.base='other';},x=>{x.releases=[{tag_name:'shared-v1.12.2-pc.1+447',draft:true}];},
    x=>{x.releases=[{tag_name:'shared-v1.12.2-pc.1+448'}];},x=>{x.original.commit='candidate';},
    x=>{x.original.version_code++;}, x=>{x.original.android='other';}, x=>{x.original.windows='other';},
    x=>{x.args.manifest.version=x.original.version;},x=>{x.args.manifest.commit=x.original.commit;}
  ]) {
    f=original447();change(f);await assert.rejects(promote(f.args));
    assert.deepEqual(f.calls,[]);assert.deepEqual(f.outputs,{});
  }
  f=original447();f.race=true;await assert.rejects(promote(f.args),/no automatic replacement/);
  assert.deepEqual(f.calls.map(x=>x[0]),['merge']);assert.deepEqual(f.outputs,{});
});

test('transition follows the protected source through a renamed PR and a changed main',async()=>{
  for (const variant of ['direct','extra-child','fake-draft','unrelated-manifest']) {
    const f=original447(), {env,context}=f.args;
    env.PROMOTE_447='';env.ORIGINALS_VERIFIED='skipped';context.eventName='pull_request';
    context.ref='refs/pull/36/merge';context.sha='candidate';context.actor='other';
    env.TESTED_BASE=f.base='new-main';f.pr.head.ref='renamed';
    if (variant!=='direct') f.head.parents[0].sha='intermediate';
    if (variant==='fake-draft'||variant==='unrelated-manifest') {
      f.releases=[{draft:variant==='fake-draft',tag_name:'shared-v1.12.2-pc.1+447',assets:[
        {name:'shared-release.json',state:'uploaded',digest:'sha256:'+'0'.repeat(64)}]}];
    }
    f.args.github.rest.git.getCommit=async({commit_sha})=>({data:commit_sha==='head'?f.head:
      {parents:[{sha:f.base},{sha:'head'}],tree:{sha:'tree'}}});
    await promote(f.args);assert.deepEqual(f.calls,[]);assert.deepEqual(f.outputs,{});
  }
});
test('a later ordinary release retains the normal checks after 447 is public',async()=>{
  const f=original447();
  f.args.env.PROMOTE_447='';f.args.env.TESTED_BASE=f.base='next-base';
  f.head.parents[0].sha='next-base';f.pr.head.ref='next-fix';
  f.releases=[{draft:false,tag_name:'shared-v1.12.2-pc.1+447',assets:[{name:'shared-release.json',state:'uploaded',
    digest:'sha256:78d337a41f12e3a36e3798ad18dd9da4d855c0bd5c6c299f39bd9fcac2d3af3d'}]}];
  await promote(f.args);
  assert.deepEqual(f.calls.map(c=>c[0]),['merge']);assert.equal(f.outputs.directory,'artifacts');
  assert.equal(f.outputs.publish,'true');
});

test('missing public digest requires the exact downloadable 447 bytes, never a rewritten manifest',async t=>{
  const w=original447().original;
  const bytes=JSON.stringify({version:w.version,protocol:w.protocol,android:w.android,commit:w.commit,
    version_code:w.version_code,channel:w.channel,windows:w.windows},null,2).replaceAll('\n','\r\n')+'\r\n';
  assert.equal(require('node:crypto').createHash('sha256').update(bytes).digest('hex'),
    '78d337a41f12e3a36e3798ad18dd9da4d855c0bd5c6c299f39bd9fcac2d3af3d');
  let variant;
  const download=t.mock.method(globalThis,'fetch',async url=>{
    assert.equal(url,'https://github.com/yuan69082-code/Operit/releases/download/shared-v1.12.2-pc.1%2B447/shared-release.json');
    if (variant==='offline') throw Error('unavailable');
    return new Response(variant==='changed'?bytes.replace('5300447','5300448'):bytes,{status:variant==='hidden'?404:200});
  });
  for (variant of ['absent','null','empty','changed','offline','hidden','missing','draft','partial','wrong digest']) {
    const f=original447();
    f.args.env.PROMOTE_447='';f.args.env.TESTED_BASE=f.base='next-base';
    f.head.parents[0].sha='next-base';f.pr.head.ref='next-fix';
    const asset={name:'shared-release.json',state:variant==='partial'?'starter':'uploaded'};
    if (variant==='null') asset.digest=null;
    if (variant==='empty') asset.digest='';
    if (variant==='wrong digest') asset.digest='sha256:'+'0'.repeat(64);
    f.releases=[{draft:variant==='draft',tag_name:'shared-v1.12.2-pc.1+447',assets:variant==='missing'?[]:[asset]}];
    const prior=download.mock.callCount();
    if (variant==='offline') await assert.rejects(promote(f.args),/unavailable/);
    else await promote(f.args);
    const allowed=['absent','null','empty'].includes(variant);
    assert.equal(download.mock.callCount()-prior,['missing','draft','partial','wrong digest'].includes(variant)?0:1,variant);
    assert.equal(f.calls.length,allowed?1:0,variant);
    assert.equal(f.outputs.publish,allowed?'true':undefined,variant);
  }
});
