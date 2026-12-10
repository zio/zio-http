import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { readFileSync, readdirSync } from 'node:fs';
import {
  AREAS,
  ICON_NAMES,
  MOST_USED,
  TASKS,
  LANDING_DOC_ID,
  areaKey,
  areaInfo,
  buildAreas,
  resolve,
} from '../src/components/ReferenceIndex/model.mjs';

// The Reference landing page lists the areas of the live `reference` sidebar. These tests load website/sidebars.js, turn
// that sidebar into the shape useDocsSidebar() gives the page, and check that model.mjs covers it: an icon and a line for
// every area, and every curated link pointing to a page the sidebar has.

const sidebars = createRequire(import.meta.url)('../sidebars.js');

// Docusaurus gives a generated-index category the page /category/<slug of its label>.
const slug = (label) =>
  label
    .toLowerCase()
    .replace(/[^\w\s-]/g, '')
    .trim()
    .replace(/\s+/g, '-');

// The sidebar label of every doc, as Docusaurus picks it: sidebar_label, else title. A doc's id is its folder plus the
// `id` of its front matter (or its file name).
function docLabels() {
  const root = new URL('../../docs/', import.meta.url);
  const labels = {};
  for (const file of readdirSync(root, { recursive: true })) {
    if (!file.endsWith('.md')) continue;
    const head = readFileSync(new URL(file, root), 'utf8').split(/^---$/m)[1] || '';
    const field = (name) => {
      const m = head.match(new RegExp(`^${name}:\\s*(.+)$`, 'm'));
      return m ? m[1].trim().replace(/^["']|["']$/g, '') : null;
    };
    const dir = file.includes('/') ? file.slice(0, file.lastIndexOf('/') + 1) : '';
    const id = dir + (field('id') || file.slice(dir.length, -3));
    labels[id] = field('sidebar_label') || field('title') || id;
  }
  return labels;
}
const labels = docLabels();

// A doc id in a sidebar is a string or { type: 'doc', id }; the page gets { type: 'link', docId, label, href }.
function toProp(item) {
  if (typeof item === 'string')
    return { type: 'link', docId: item, label: labels[item] || item, href: `/${item}` };
  if (item.type === 'doc')
    return {
      type: 'link',
      docId: item.id,
      label: item.label || item.id,
      href: `/${item.id}`,
    };
  if (item.type === 'category') {
    const link = item.link || {};
    const href =
      link.type === 'doc'
        ? `/${link.id}`
        : link.type === 'generated-index'
          ? `/category/${slug(item.label)}`
          : undefined;
    const items = item.items.filter(Boolean).map(toProp);
    // As Docusaurus does: a category without items becomes a link to its page, with the category's label.
    if (items.length === 0)
      return { type: 'link', docId: link.id, label: item.label, href };
    return { type: 'category', label: item.label, href, items };
  }
  return item;
}

const reference = sidebars.reference.filter(Boolean).map(toProp);

test('the reference sidebar starts with the landing page', () => {
  assert.equal(reference[0].docId, LANDING_DOC_ID);
});

test('every top-level area of the sidebar has an icon and a line in model.mjs', () => {
  const areas = reference.filter((item) => item.docId !== LANDING_DOC_ID);
  const missing = areas.filter((item) => !areaInfo(item)).map(areaKey);
  assert.deepEqual(
    missing,
    [],
    `add these to AREAS in model.mjs: ${missing.join(', ')}`,
  );
});

test('model.mjs describes no area that the sidebar does not have', () => {
  const keys = new Set(
    reference.flatMap((item) => [areaKey(item), item.label]),
  );
  const stale = Object.keys(AREAS).filter((key) => !keys.has(key));
  assert.deepEqual(
    stale,
    [],
    `remove these from AREAS in model.mjs: ${stale.join(', ')}`,
  );
});

test('every icon named in model.mjs is one that icons.js draws', () => {
  const source = readFileSync(
    new URL('../src/components/ReferenceIndex/icons.js', import.meta.url),
    'utf8',
  );
  const drawn = [...source.matchAll(/^ {2}(\w+): Lu\w+,$/gm)].map((m) => m[1]);
  assert.deepEqual([...drawn].sort(), [...ICON_NAMES].sort());
  const used = [
    ...Object.values(AREAS).map((area) => area.icon),
    ...MOST_USED.map((card) => card.icon),
  ];
  assert.deepEqual(
    used.filter((name) => !ICON_NAMES.includes(name)),
    [],
  );
});

test('every most-used card and every task link points to a page in the sidebar', () => {
  const targets = [
    ...MOST_USED.map((card) => card.target),
    ...TASKS.flatMap((task) => task.links),
  ];
  const broken = targets.filter((target) => !resolve(reference, target));
  assert.deepEqual(broken, []);
});

test('there are eight most-used cards and eight tasks, so the grid fills even rows', () => {
  assert.equal(MOST_USED.length, 8);
  assert.equal(TASKS.length, 8);
});

test('a category named by a link is named once in the sidebar', () => {
  const labels = [];
  const walk = (items) =>
    items.forEach(
      (item) =>
        item.type === 'category' && (labels.push(item.label), walk(item.items)),
    );
  walk(reference);
  const named = [
    ...MOST_USED.map((card) => card.target),
    ...TASKS.flatMap((task) => task.links),
  ]
    .filter((target) => target.category)
    .map((target) => target.category);
  for (const label of new Set(named)) {
    assert.equal(labels.filter((l) => l === label).length, 1, label);
  }
});

test('the areas list every page of the reference sidebar exactly once', () => {
  const pages = [];
  const walk = (items) =>
    items.forEach((item) => {
      if (item.type === 'link') pages.push(item.href);
      if (item.type === 'category') {
        if (item.href && !item.href.startsWith('/category/'))
          pages.push(item.href);
        walk(item.items);
      }
    });
  walk(reference.filter((item) => item.docId !== LANDING_DOC_ID));
  const listed = buildAreas(reference).flatMap((area) => [
    ...(area.href ? [area.href] : []),
    ...area.groups.flatMap((group) => [
      ...(group.href ? [group.href] : []),
      ...group.pages.map((p) => p.href),
    ]),
  ]);
  assert.equal(new Set(pages).size, pages.length, 'a page is twice in the sidebar');
  assert.equal(listed.length, pages.length, 'a page is listed twice');
  assert.deepEqual([...listed].sort(), [...pages].sort());
});

test('an area follows the sidebar: its pages, groups and count', () => {
  const sidebar = [
    {
      type: 'link',
      docId: LANDING_DOC_ID,
      label: 'Reference',
      href: '/reference/',
    },
    {
      type: 'category',
      label: 'HTTP Messages',
      href: '/category/http-messages',
      items: [
        {
          type: 'link',
          docId: 'reference/request',
          label: 'Request',
          href: '/reference/request',
        },
        {
          type: 'category',
          label: 'Headers',
          href: '/reference/headers/',
          items: [
            {
              type: 'link',
              docId: 'reference/headers/session/cookies',
              label: 'Cookies',
              href: '/c',
            },
          ],
        },
      ],
    },
    {
      type: 'category',
      label: 'WebSocket',
      href: '/reference/socket/',
      items: [
        {
          type: 'link',
          docId: 'reference/socket/websocketframe',
          label: 'WebSocketFrame',
          href: '/w',
        },
      ],
    },
    {
      type: 'link',
      docId: 'reference/new-page',
      label: 'New Page',
      href: '/reference/new-page',
    },
  ];
  const [messages, socket, added] = buildAreas(sidebar);
  // A generated index is not a page of its own: no link to it, not counted.
  assert.equal(messages.href, null);
  assert.equal(messages.count, 3);
  assert.deepEqual(messages.groups, [
    {
      title: null,
      href: null,
      pages: [{ label: 'Request', href: '/reference/request' }],
    },
    {
      title: 'Headers',
      href: '/reference/headers/',
      pages: [{ label: 'Cookies', href: '/c' }],
    },
  ]);
  // A category's own doc page is linked and counted.
  assert.equal(socket.href, '/reference/socket/');
  assert.equal(socket.count, 2);
  // A page the data does not know yet still shows up, with the fallback icon and no line.
  assert.deepEqual(
    [added.name, added.icon, added.text, added.count],
    ['New Page', 'book', null, 1],
  );
});

// docs/reference/index.md repeats the areas as a plain Markdown list, for readers of the page source (llms.txt, the
// Markdown copy of the page). It must name every area in sidebar order with its line from AREAS. An area with a page of
// its own links to it; an area whose category has only a generated index (which mdoc cannot check and the Markdown copy
// does not have) is plain text, followed by links to the pages directly under it.
test('the plain list in docs/reference/index.md matches the areas', () => {
  const page = readFileSync(
    new URL('../../docs/reference/index.md', import.meta.url),
    'utf8',
  );
  const mdLink = ({ label, href }) =>
    `[${label}](${href.replace(/^\/reference\//, '')}.md)`;
  const actual = page.split('\n').filter((line) => line.startsWith('- '));
  const expected = buildAreas(reference).map((area) =>
    area.href
      ? `- ${mdLink({ label: area.name, href: area.href })}: ${area.text}`
      : `- ${area.name}: ${area.text} Pages: ${area.groups
          .flatMap((group) =>
            group.title === null
              ? group.pages
              : group.href
                ? [{ label: group.title, href: group.href }]
                : [],
          )
          .map(mdLink)
          .join(', ')}.`,
  );
  assert.deepEqual(actual, expected);
});
