const fs = require('node:fs');

async function hasPublished447(github, repo) {
  const releases = await github.paginate(github.rest.repos.listReleases, {...repo, per_page: 100});
  const release = releases.find(r => r.draft === false && r.tag_name === 'shared-v1.12.2-pc.1+447');
  const files = release?.assets?.filter(a => a.name === 'shared-release.json') || [];
  if (files.length !== 1 || files[0].state !== 'uploaded') return false;
  const expected = 'sha256:78d337a41f12e3a36e3798ad18dd9da4d855c0bd5c6c299f39bd9fcac2d3af3d';
  const digest = files[0].digest;
  if (digest != null && digest !== '') return digest === expected;
  // Hash the public bytes (including original CRLF) and never follow an asset URL supplied in metadata.
  const url = 'https://github.com/yuan69082-code/Operit/releases/download/shared-v1.12.2-pc.1%2B447/shared-release.json';
  const response = await fetch(url, {signal: AbortSignal.timeout(20000)});
  if (response.status !== 200) return false;
  const body = Buffer.from(await response.arrayBuffer());
  return 'sha256:' + require('node:crypto').createHash('sha256').update(body).digest('hex') === expected;
}

// The release job runs only after every build/test dependency succeeded.
module.exports = async function promote({github, core, context, env = process.env, manifest = JSON.parse(fs.readFileSync('artifacts/windows/shared-release.json', 'utf8'))}) {
  const repo = context.repo;
  const candidate = env.CANDIDATE_SHA;
  const prNumber = Number(env.PR_NUMBER || 0);
  if (manifest.commit !== candidate) throw new Error('Artifact commit differs from tested candidate');
  if (!manifest.version.endsWith(`+${context.runNumber}`)) throw new Error('Artifact version differs from build run');
  const built = (await github.rest.git.getCommit({...repo, commit_sha: candidate})).data;
  const source = '6cac2a2c123d79a83b96d4963df8eb899338b4c4';
  const transition = repo.owner === 'yuan69082-code' && repo.repo === 'Operit';
  // This guard travels with the change, including renamed PRs and rebases. It retires
  // only when the exact 447 manifest is public, not just when main moves.
  const held = transition && !await hasPublished447(github, repo);
  let original = false;
  if (env.PROMOTE_447 && !prNumber) throw Error('447 requires a reviewed PR');
  if (held && !prNumber) throw Error('Pending 447 transition cannot be delivered from main');
  const dispatch = async (number) => {
    if (original) throw Error('447 candidate changed, no automatic replacement is authorized');
    await github.rest.actions.createWorkflowDispatch({...repo, workflow_id: 'shared-desktop.yml',
      ref: 'main', inputs: {pr_number: String(number)}});
    core.notice('Main changed: a fresh candidate build was scheduled; old artifacts will not be published.');
  };
  let target = candidate;
  if (prNumber) {
    const pr = (await github.rest.pulls.get({...repo, pull_number: prNumber})).data;
    if (pr.head.repo.full_name !== `${repo.owner}/${repo.repo}` || pr.user.login !== repo.owner || pr.draft || pr.base.ref !== 'main') {
      throw new Error('Automatic delivery is limited to owner-authored, same-repository, non-draft PRs to main');
    }
    if (pr.head.sha !== env.TESTED_HEAD) {
      core.notice('PR head changed; its new run owns delivery.');
      return;
    }
    const branch = 'ci/promote-verified-447';
    const base = 'bf6552ec074aeb77ac338928828435f75ea7225a';
    const head = (await github.rest.git.getCommit({...repo, commit_sha: pr.head.sha})).data;
    original = held || head.parents?.some(p => p.sha === source) || pr.head.ref === branch ||
      env.TESTED_BASE === base || Boolean(env.PROMOTE_447);
    if (original) {
      if (!env.PROMOTE_447) { core.notice('Holding this PR for explicit 447 delivery approval'); return; }
      if (repo.owner !== 'yuan69082-code' || repo.repo !== 'Operit' || pr.head.ref !== branch ||
          context.eventName !== 'workflow_dispatch' || context.actor !== repo.owner || context.ref !== 'refs/heads/'+branch ||
          env.ORIGINALS_VERIFIED !== 'success' || env.GITHUB_TRIGGERING_ACTOR !== repo.owner ||
          context.sha !== pr.head.sha || env.PROMOTE_447 !== pr.head.sha || env.TESTED_BASE !== base ||
          pr.state !== 'open' || pr.merged || pr.merge_commit_sha !== candidate || built.parents?.length !== 2 ||
          built.parents[0].sha !== base || built.parents[1].sha !== pr.head.sha) throw Error('Unapproved 447 transition');
      if (head.parents?.length !== 1 || head.parents[0].sha !== source || head.tree.sha !== built.tree.sha) {
        throw Error('PR must be one reviewed metadata commit over the tested application');
      }
      const old = JSON.parse(fs.readFileSync('originals/windows/shared-release.json', 'utf8'));
      const url = 'https://github.com/yuan69082-code/Operit/releases/download/shared-v1.12.2-pc.1+447/';
      if (old.commit !== source || old.version !== '1.12.2-pc.1+447' || old.version_code !== 5300447 ||
          old.windows !== url+'operit-windows.zip' || old.android !== url+'app-debug.apk' ||
          old.protocol !== 1 || old.channel !== 'preview') throw Error('Unexpected original manifest');
      const before = await github.paginate(github.rest.repos.listReleases, {...repo, per_page: 100});
      if (before.some(r => r.tag_name.startsWith('shared-v') && Number(r.tag_name.split('+').pop()) > 442)) {
        throw Error('Shared releases moved, do not promote 447');
      }
    }
    if (pr.merged) {
      target = pr.merge_commit_sha;
    } else {
      if (pr.state !== 'open') return;
      const main = (await github.rest.git.getRef({...repo, ref: 'heads/main'})).data.object.sha;
      if (main !== env.TESTED_BASE) { await dispatch(prNumber); return; }
      const result = (await github.rest.pulls.merge({...repo, pull_number: prNumber,
        sha: env.TESTED_HEAD, merge_method: 'merge'})).data;
      if (!result.merged) throw new Error('GitHub did not merge the verified PR');
      target = result.sha;
    }
  }
  const merged = (await github.rest.git.getCommit({...repo, commit_sha: target})).data;
  if (merged.tree.sha !== built.tree.sha) {
    // A concurrent main update won the race with the merge API. Build actual main before release.
    await dispatch(0);
    return;
  }
  const main = (await github.rest.git.getRef({...repo, ref: 'heads/main'})).data.object.sha;
  if (main !== target) { await dispatch(0); return; }
  const releases = await github.paginate(github.rest.repos.listReleases, {...repo, per_page: 100});
  const tag = original ? 'shared-v1.12.2-pc.1+447' : `shared-v${manifest.version}`;
  if (releases.some(r => !r.draft && r.tag_name === tag)) {
    core.notice('This verified version is already published.');
    return;
  }
  // Run numbers are monotonic within this workflow. Never publish an older completed run late.
  if (releases.some(r => !r.draft && r.tag_name.startsWith('shared-v') &&
      Number(r.tag_name.split('+').pop()) > (original ? 447 : context.runNumber))) {
    if (prNumber) await dispatch(0);
    core.notice('A newer version already exists; this run will not publish an older update.');
    return;
  }
  if (original && releases.some(r => r.draft && r.tag_name === tag)) throw Error('Conflicting draft');
  core.setOutput('directory', original ? 'originals' : 'artifacts');
  core.setOutput('publish', 'true');
  core.setOutput('target', target);
};
