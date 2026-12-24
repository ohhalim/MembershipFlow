'use strict';

const WORK_TYPES = ['feat', 'fix', 'refactor', 'chore', 'test', 'docs', 'setting', 'hotfix', 'perf'];
const RELEASE_TYPE = 'release';
const DEFAULT_TYPE = 'feat';
const TITLE_TYPES = [...WORK_TYPES, RELEASE_TYPE];
const LABEL_TYPES = [
  ['hotfix', 'hotfix'],
  ['release', RELEASE_TYPE],
  ['refactor', 'refactor'],
  ['fix', 'fix'],
  ['setting', 'setting'],
  ['chore', 'chore'],
  ['test', 'test'],
  ['docs', 'docs'],
  ['perf', 'perf'],
  ['feat', 'feat'],
  ['bug', 'fix'],
  ['documentation', 'docs'],
];

const BOT_LOGIN = 'github-actions[bot]';
const MARKER_PREFIX = '<!-- auto-create-branch:';
const NEEDS_KEYWORD = 'needs-keyword';

function decideType(issue) {
  const title = (issue.title || '').trim();
  const match = title.match(/^(?:\[([a-z]+)\]|([a-z]+)(?:\([^)]*\))?!?)\s*:/i);
  const titleType = match && (match[1] || match[2]).toLowerCase();
  if (TITLE_TYPES.includes(titleType)) {
    return { type: titleType, typeSource: 'title' };
  }

  const labels = (issue.labels || []).map((label) => label.name.toLowerCase());
  const labelType = LABEL_TYPES.find(([name]) => labels.includes(name));
  if (labelType) {
    return { type: labelType[1], typeSource: 'label' };
  }

  return { type: DEFAULT_TYPE, typeSource: 'default' };
}

function decideKeyword(body) {
  const match = (body || '').match(/###\s*Branch Keyword\s*\n([^\n]+)/i);
  if (!match || match[1].trim().startsWith('#')) {
    return '';
  }
  return match[1]
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9-]/g, '-')
    .replace(/-+/g, '-')
    .replace(/^-|-$/g, '')
    .slice(0, 30);
}

function decide(issue) {
  const { type, typeSource } = decideType(issue);
  const keyword = decideKeyword(issue.body);
  const branch = keyword && type !== RELEASE_TYPE ? `${type}/${issue.number}/${keyword}` : '';
  return { type, typeSource, keyword, branch };
}

function describeType({ type, typeSource }) {
  if (typeSource === 'title') return `종류는 제목에서 읽은 \`${type}\` 입니다.`;
  if (typeSource === 'label') return `제목에 종류가 없어 라벨을 보고 \`${type}\` 로 정했습니다.`;
  return `제목과 라벨에 종류가 없어 \`${type}\` 로 정했습니다.`;
}

function keywordGuide(issue, decision) {
  const target =
    decision.type === RELEASE_TYPE
      ? '`develop → main` PR을'
      : `\`${decision.type}/${issue.number}/키워드\` 브랜치를`;
  return [
    '브랜치를 만들지 않았습니다. 이슈 본문에 브랜치 이름으로 쓸 영문 키워드가 없습니다.',
    '',
    `본문에 아래 두 줄을 추가해 저장하면 ${target} 자동으로 만듭니다. 키워드는 영문 소문자, 숫자, 하이픈으로 적어 주세요.`,
    '',
    '```text',
    '### Branch Keyword',
    'watchlist-delete',
    '```',
    '',
    `${describeType(decision)} 다르면 제목을 \`fix: 제목\`, \`fix(범위): 제목\`, \`[Fix]: 제목\` 중 한 형식으로 함께 고쳐 주세요.`,
    `쓸 수 있는 종류: ${WORK_TYPES.join(', ')}`,
  ].join('\n');
}

async function findBranch({ github, context }, issueNumber) {
  const branches = await github.paginate(github.rest.repos.listBranches, {
    ...context.repo,
    per_page: 100,
  });
  const pattern = new RegExp(`^[a-z]+/${issueNumber}/`);
  return branches.map((branch) => branch.name).find((name) => pattern.test(name));
}

async function findComment({ github, context }, issueNumber) {
  const comments = await github.paginate(github.rest.issues.listComments, {
    ...context.repo,
    issue_number: issueNumber,
    per_page: 100,
  });
  return comments.find(
    (comment) => comment.user?.login === BOT_LOGIN && comment.body?.startsWith(MARKER_PREFIX),
  );
}

async function writeComment({ github, context }, issueNumber, previous, state, text) {
  const body = `${MARKER_PREFIX}${state} -->\n${text}`;
  if (!previous) {
    await github.rest.issues.createComment({ ...context.repo, issue_number: issueNumber, body });
  } else if (previous.body !== body) {
    await github.rest.issues.updateComment({ ...context.repo, comment_id: previous.id, body });
  }
}

async function createBranch({ github, context }, { type, branch }) {
  const ref = type === 'hotfix' ? 'heads/main' : 'heads/develop';
  const { data: base } = await github.rest.git.getRef({ ...context.repo, ref });
  await github.rest.git.createRef({
    ...context.repo,
    ref: `refs/heads/${branch}`,
    sha: base.object.sha,
  });
}

async function openReleasePullRequest({ github, context }, issue) {
  const { data: openPulls } = await github.rest.pulls.list({
    ...context.repo,
    state: 'open',
    head: `${context.repo.owner}:develop`,
    base: 'main',
  });
  if (openPulls.length > 0) {
    return openPulls[0].html_url;
  }

  const { data: pull } = await github.rest.pulls.create({
    ...context.repo,
    title: issue.title.replace(/^\[Release\]\s*:\s*/i, 'release: '),
    head: 'develop',
    base: 'main',
    body: `${issue.body || ''}\n\nCloses #${issue.number}`,
  });
  return pull.html_url;
}

async function run({ github, context, core }) {
  const client = { github, context };
  const { action, issue } = context.payload;
  const edited = action === 'edited';

  if (edited && issue.state !== 'open') {
    core.info('닫힌 이슈라서 건너뜁니다.');
    return;
  }

  const existingBranch = await findBranch(client, issue.number);
  if (existingBranch) {
    core.info(`이미 브랜치가 있어 건너뜁니다: ${existingBranch}`);
    return;
  }

  const decision = decide(issue);
  const isRelease = decision.type === RELEASE_TYPE;
  const comment = await findComment(client, issue.number);
  const waitingForKeyword = comment?.body.startsWith(`${MARKER_PREFIX}${NEEDS_KEYWORD} `);

  if (isRelease && edited && !waitingForKeyword) {
    core.info('이미 처리한 릴리즈 이슈라서 건너뜁니다.');
    return;
  }

  if (!decision.keyword) {
    await writeComment(client, issue.number, comment, NEEDS_KEYWORD, keywordGuide(issue, decision));
    core.info('본문에 Branch Keyword가 없어 브랜치를 만들지 않았습니다. 이슈의 안내 댓글을 확인해주세요.');
    return;
  }

  let result;
  try {
    if (isRelease) {
      const url = await openReleasePullRequest(client, issue);
      result = `별도 release 브랜치 없이 \`develop → main\` PR을 생성했습니다: ${url}`;
    } else {
      await createBranch(client, decision);
      const note = decision.typeSource === 'default' ? ` ${describeType(decision)}` : '';
      result = `브랜치 \`${decision.branch}\` 가 생성되었습니다.${note}`;
    }
  } catch (error) {
    const target = isRelease ? '`develop → main` PR' : '브랜치';
    await writeComment(client, issue.number, comment, 'failed', `${target} 생성에 실패했습니다. Actions 로그를 확인해주세요.`);
    core.setFailed(error.message);
    return;
  }
  await writeComment(client, issue.number, comment, 'done', result);
}

module.exports = { WORK_TYPES, decide, run };
