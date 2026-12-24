'use strict';

const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { test } = require('node:test');

const { WORK_TYPES, decide, run } = require('./auto-create-branch.js');
const pastIssues = require('./auto-create-branch-issues.json');

const validateScript = join(__dirname, 'validate-pr-flow.sh');
const workedOnMistypedBranch = [592, 600];
const keywordBody = '## 문제\n\n설명\n\n### Branch Keyword\n\nsample-keyword\n';

function issueOf(overrides) {
  return { number: 700, title: '제목', labels: [], body: keywordBody, state: 'open', ...overrides };
}

function typeOf(title, ...labels) {
  return decide(issueOf({ title, labels: labels.map((name) => ({ name })) })).type;
}

function branchTypeOf(branch) {
  return branch.split('/')[0];
}

function passesValidation(branch) {
  return spawnSync('bash', [validateScript, 'develop', branch]).status === 0;
}

function fakeGitHub({ branches = [], comments = [], openPulls = [], failOn } = {}) {
  const state = {
    branches: [...branches],
    bases: [],
    comments: [...comments],
    openPulls: [...openPulls],
    commentWrites: 0,
    createdPulls: 0,
    failures: [],
  };
  const guard = (name) => {
    if (failOn === name) throw new Error(`${name} failed`);
  };
  const rest = {
    repos: { listBranches: async () => state.branches.map((name) => ({ name })) },
    git: {
      getRef: async ({ ref }) => ({ data: { object: { sha: `sha-of-${ref}` } } }),
      createRef: async ({ ref, sha }) => {
        guard('createRef');
        state.branches.push(ref.replace('refs/heads/', ''));
        state.bases.push(sha.replace('sha-of-heads/', ''));
      },
    },
    issues: {
      listComments: async () => state.comments,
      createComment: async ({ body }) => {
        state.commentWrites += 1;
        state.comments.push({ id: state.comments.length + 1, body, user: { login: 'github-actions[bot]' } });
      },
      updateComment: async ({ comment_id: id, body }) => {
        state.commentWrites += 1;
        state.comments.find((comment) => comment.id === id).body = body;
      },
    },
    pulls: {
      list: async () => ({ data: state.openPulls }),
      create: async ({ title }) => {
        guard('createPull');
        state.createdPulls += 1;
        const pull = { html_url: 'https://example.com/pull/1', title };
        state.openPulls.push(pull);
        return { data: pull };
      },
    },
  };
  const github = { rest, paginate: async (method, parameters) => method(parameters) };
  const core = { info: () => {}, setFailed: (message) => state.failures.push(message) };
  const send = (action, issue) =>
    run({ github, core, context: { repo: { owner: 'owner', repo: 'repo' }, payload: { action, issue } } });
  return { state, send };
}

test('작업 종류 목록이 validate-pr-flow.sh 와 같다', () => {
  const source = readFileSync(validateScript, 'utf8');
  const allowed = source.match(/\^\(([a-z|]+)\)\/\[0-9\]\+\//);
  assert.ok(allowed, 'validate-pr-flow.sh 에서 허용 목록을 찾지 못했습니다');
  assert.deepEqual([...WORK_TYPES].sort(), allowed[1].split('|').sort());
});

test('모든 종류를 세 가지 제목 형식에서 읽고 허용되는 브랜치 이름을 만든다', () => {
  for (const type of WORK_TYPES) {
    const capitalized = type[0].toUpperCase() + type.slice(1);
    for (const title of [`[${capitalized}]: 제목`, `[${type}]: 제목`, `${type}(price-alert): 제목`, `${type}: 제목`]) {
      const { branch } = decide(issueOf({ title }));
      assert.equal(branch, `${type}/700/sample-keyword`, title);
    }
    assert.ok(passesValidation(`${type}/700/sample-keyword`), type);
  }
});

test('제목의 종류가 라벨보다 우선한다', () => {
  assert.equal(typeOf('[Hotfix]: 제목', 'bug'), 'hotfix');
  assert.equal(typeOf('refactor: 제목', 'enhancement', 'feat'), 'refactor');
});

test('제목에 종류가 없으면 라벨을 보고 라벨도 없으면 feat 로 정한다', () => {
  assert.equal(typeOf('제목', 'setting'), 'setting');
  assert.equal(typeOf('제목', 'bug'), 'fix');
  assert.equal(typeOf('제목', 'documentation'), 'docs');
  assert.equal(typeOf('제목', 'feat', 'bug'), 'feat');
  assert.equal(typeOf('ops(deploy): 제목', 'bug'), 'fix');
  assert.equal(typeOf('README 갱신: 결제 경로 반영'), 'feat');
  assert.equal(typeOf('제목', 'enhancement'), 'feat');
});

test('키워드를 브랜치 이름에 쓸 수 있게 정리한다', () => {
  const keywordOf = (body) => decide(issueOf({ body })).keyword;
  assert.equal(keywordOf('### Branch Keyword\nprice-collector'), 'price-collector');
  assert.equal(keywordOf('### Branch Keyword\r\n\r\nprice-collector\r\n'), 'price-collector');
  assert.equal(keywordOf('### Branch Keyword\n\n`Price Collector`\n'), 'price-collector');
  assert.equal(keywordOf("### Branch Keyword\n\nx'; await evil(`id`) //\n"), 'x-await-evil-id');
});

test('키워드가 없거나 비어 있거나 한글뿐이면 브랜치 이름을 만들지 않는다', () => {
  for (const body of [null, '', '설명', '### Branch Keyword', '### Branch Keyword\n\n### API 명세\n', '### Branch Keyword\n\n가격 수집\n']) {
    const decision = decide(issueOf({ body }));
    assert.equal(decision.keyword, '', String(body));
    assert.equal(decision.branch, '', String(body));
  }
});

test('지난 이슈의 제목으로 정한 종류가 실제 작업한 브랜치와 같다', () => {
  for (const issue of pastIssues.filter(({ body }) => /### Branch Keyword/.test(body))) {
    const { type, branch } = decide(issue);
    if (workedOnMistypedBranch.includes(issue.number)) {
      assert.equal(type, 'fix', `#${issue.number}`);
      assert.equal(branchTypeOf(issue.workedBranch), 'feat', `#${issue.number}`);
    } else {
      assert.equal(branch, issue.workedBranch, `#${issue.number}`);
    }
    assert.ok(passesValidation(branch), branch);
  }
});

test('키워드가 없던 지난 이슈는 브랜치를 만들지 않는다', () => {
  const missing = pastIssues.filter(({ body }) => !/### Branch Keyword/.test(body));
  assert.deepEqual(missing.map(({ number }) => number), [412, 415, 417, 424, 435]);
  for (const issue of missing) {
    assert.equal(decide(issue).branch, '', `#${issue.number}`);
  }
  assert.equal(decide(missing.at(-1)).type, 'hotfix');
});

test('이슈를 열면 develop 에서 브랜치를 만들고 댓글로 알린다', async () => {
  const { state, send } = fakeGitHub({ branches: ['develop', 'feat/70/other', 'fix/7001/other'] });
  await send('opened', issueOf({ title: 'fix(collect): 제목' }));
  assert.deepEqual(state.branches.slice(3), ['fix/700/sample-keyword']);
  assert.equal(state.comments.length, 1);
  assert.match(state.comments[0].body, /브랜치 `fix\/700\/sample-keyword` 가 생성되었습니다\.$/);
  assert.deepEqual(state.failures, []);
});

test('종류를 찾지 못해 feat 로 정하면 댓글에 적는다', async () => {
  const { state, send } = fakeGitHub();
  await send('opened', issueOf({ title: '제목' }));
  assert.deepEqual(state.branches, ['feat/700/sample-keyword']);
  assert.match(state.comments[0].body, /제목과 라벨에 종류가 없어 `feat` 로 정했습니다/);
});

test('키워드가 없으면 한 번만 안내하고 본문을 고치면 브랜치를 만든다', async () => {
  const { state, send } = fakeGitHub();
  const withoutKeyword = issueOf({ title: 'docs: 제목', body: '설명' });

  await send('opened', withoutKeyword);
  assert.deepEqual(state.branches, []);
  assert.deepEqual(state.failures, []);
  assert.equal(state.comments.length, 1);
  assert.match(state.comments[0].body, /### Branch Keyword/);
  assert.match(state.comments[0].body, /`docs\/700\/키워드`/);

  await send('edited', { ...withoutKeyword, body: '설명 보충' });
  await send('edited', { ...withoutKeyword, body: '설명 한 번 더 보충' });
  assert.equal(state.commentWrites, 1);

  await send('edited', { ...withoutKeyword, body: keywordBody });
  assert.deepEqual(state.branches, ['docs/700/sample-keyword']);
  assert.equal(state.comments.length, 1);
  assert.match(state.comments[0].body, /가 생성되었습니다/);

  const writes = state.commentWrites;
  await send('edited', { ...withoutKeyword, title: 'fix: 제목', body: keywordBody });
  assert.deepEqual(state.branches, ['docs/700/sample-keyword']);
  assert.equal(state.commentWrites, writes);
});

test('종류나 키워드가 달라도 그 이슈의 브랜치가 있으면 아무것도 하지 않는다', async () => {
  const { state, send } = fakeGitHub({ branches: ['feat/700/old-keyword'] });
  await send('edited', issueOf({ title: 'fix: 제목' }));
  await send('edited', issueOf({ title: 'fix: 제목', body: '설명' }));
  assert.deepEqual(state.branches, ['feat/700/old-keyword']);
  assert.equal(state.commentWrites, 0);
});

test('닫힌 이슈를 고치면 아무것도 하지 않는다', async () => {
  const { state, send } = fakeGitHub();
  await send('edited', issueOf({ state: 'closed' }));
  await send('edited', issueOf({ state: 'closed', body: '설명' }));
  assert.deepEqual(state.branches, []);
  assert.equal(state.commentWrites, 0);
});

test('다른 사람이 안내 표시를 따라 적은 댓글은 고치지 않는다', async () => {
  const copied = { id: 1, body: '<!-- auto-create-branch:needs-keyword -->\n인용', user: { login: 'someone' } };
  const { state, send } = fakeGitHub({ comments: [copied] });
  await send('opened', issueOf({ title: 'fix: 제목' }));
  assert.equal(state.comments.length, 2);
  assert.match(state.comments[0].body, /인용$/);
});

test('브랜치 생성에 실패하면 실행도 실패로 끝내고 다시 고치면 재시도한다', async () => {
  const failing = fakeGitHub({ failOn: 'createRef' });
  await failing.send('opened', issueOf({ title: 'fix: 제목' }));
  assert.deepEqual(failing.state.failures, ['createRef failed']);
  assert.match(failing.state.comments[0].body, /브랜치 생성에 실패했습니다/);

  const retried = fakeGitHub({ comments: failing.state.comments });
  await retried.send('edited', issueOf({ title: 'fix: 제목' }));
  assert.deepEqual(retried.state.branches, ['fix/700/sample-keyword']);
  assert.match(retried.state.comments[0].body, /가 생성되었습니다/);
});

test('릴리즈는 브랜치 없이 PR을 만들고 본문을 고쳐도 다시 만들지 않는다', async () => {
  const { state, send } = fakeGitHub();
  const release = issueOf({ title: '[Release]: 12월 배포', body: '설명' });

  await send('opened', release);
  assert.equal(state.createdPulls, 0);
  assert.match(state.comments[0].body, /`develop → main` PR을 자동으로 만듭니다/);

  await send('edited', { ...release, body: keywordBody });
  assert.equal(state.createdPulls, 1);
  assert.equal(state.openPulls[0].title, 'release: 12월 배포');

  state.openPulls.length = 0;
  await send('edited', { ...release, body: `${keywordBody}\n보충` });
  assert.equal(state.createdPulls, 1);
  assert.deepEqual(state.branches, []);
  assert.equal(state.comments.length, 1);
});

test('긴급 수정 브랜치는 main에서, 나머지는 develop에서 만든다', async () => {
  for (const [title, base] of [
    ['hotfix: 제목', 'main'],
    ['[Hotfix]: 제목', 'main'],
    ['fix: 제목', 'develop'],
    ['제목', 'develop'],
  ]) {
    const { state, send } = fakeGitHub();
    await send('opened', issueOf({ title }));
    assert.deepEqual(state.bases, [base], title);
  }
});
