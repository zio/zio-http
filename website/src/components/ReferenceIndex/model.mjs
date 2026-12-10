// The data and the pure functions behind the Reference landing page (index.js).
//
// The list of areas is not kept here: the page reads the live `reference` sidebar (website/sidebars.js) with
// useDocsSidebar(), so a page added to, renamed in or removed from the sidebar shows up on the landing page with the
// next build. This file holds only what the sidebar does not know: an icon and a one-line description for each top-level
// area, the "Most used types" cards and the "What do you need to do?" tasks. Every link in it names a doc id or a sidebar
// category label and is resolved through the sidebar, so it cannot point to a page that is not there.
// website/test/reference-index.test.mjs checks that each area has an entry and that every link resolves.

// The icon names that icons.js can draw. An unknown name falls back to `book`.
export const ICON_NAMES = [
  'book',
  'compass',
  'server',
  'send',
  'route',
  'function',
  'inbox',
  'reply',
  'mail',
  'code',
  'braces',
  'layers',
  'package',
  'socket',
  'flask',
  'sliders',
  'sparkles',
];

// One entry per top-level item of the reference sidebar, keyed by areaKey(): a category by its label, a single page by
// its doc id. `name` replaces the sidebar label where that label is not the name the page is known by.
export const AREAS = {
  'reference/overview': {
    icon: 'compass',
    text: 'The core types, Routes, Route, Handler, Server and Client, and how they fit together.',
  },
  'reference/server': {
    icon: 'server',
    text: 'Start a server and configure TLS, binding, compression, timeouts and graceful shutdown.',
  },
  'reference/client': {
    icon: 'send',
    text: 'Send requests, streaming or batched, set headers and URLs, and add client aspects.',
  },
  Routing: {
    icon: 'route',
    text: 'How a request is matched to a handler: routes, route patterns and path codecs.',
  },
  'reference/handler': {
    name: 'Handler',
    icon: 'function',
    text: 'Build handlers from values, effects and streams, and give them status codes and timeouts.',
  },
  'HTTP Messages': {
    icon: 'mail',
    text: 'Request, Response and Status, headers and cookies, and the message body.',
  },
  'reference/template': {
    name: 'Template DSL',
    icon: 'code',
    text: 'Write HTML pages in Scala with Template2, checked at compile time, and serve them.',
  },
  'Declarative Endpoints': {
    icon: 'braces',
    text: "Describe an endpoint's inputs, outputs and errors as data with Endpoint and HttpCodec.",
  },
  Aspects: {
    icon: 'layers',
    text: 'Middleware and HandlerAspect for cross-cutting concerns, and the ProtocolStack beneath them.',
  },
  'Request-scoped Context': {
    icon: 'package',
    text: 'Pass values such as the current user from middleware to handlers, through the ZIO environment or a RequestStore.',
  },
  WebSocket: {
    icon: 'socket',
    text: 'Serve WebSocket connections from a handler, and the frames they send and receive.',
  },
  'Testing (Testkit)': {
    name: 'Testing',
    icon: 'flask',
    text: 'Test routes and clients with TestServer, TestClient, TestChannel and HttpTestAspect.',
  },
  Configs: {
    icon: 'sliders',
    text: 'The fields of Server.Config, NettyConfig, ConnectionPoolConfig, the DNS resolver config and the OpenAPI config.',
  },
  'Datastar SDK': {
    icon: 'sparkles',
    text: 'Server-driven pages with Datastar: its HTML attributes, reading signals, and the events a server sends.',
  },
};

// A target is { doc: '<doc id>' } or { category: '<sidebar category label>' }. A page that is a category's own page
// (Endpoint, Body, Headers) has no doc id in the sidebar the page reads, so it is named by its category.
export const MOST_USED = [
  {
    icon: 'server',
    name: 'Server',
    target: { doc: 'reference/server' },
    text: 'Serves your routes; Server.Config sets the address, TLS, compression and limits.',
  },
  {
    icon: 'send',
    name: 'Client',
    target: { doc: 'reference/client' },
    text: 'Sends a Request and returns a Response, reusing pooled connections.',
  },
  {
    icon: 'route',
    name: 'Routes',
    target: { doc: 'reference/routing/routes' },
    text: 'A routing table: each Route pairs a RoutePattern with a Handler.',
  },
  {
    icon: 'function',
    name: 'Handler',
    target: { doc: 'reference/handler' },
    text: 'A function from an input, usually a Request, to an effect that produces the output, usually a Response.',
  },
  {
    icon: 'inbox',
    name: 'Request',
    target: { doc: 'reference/request' },
    text: 'The method, URL, headers and body of an HTTP request.',
  },
  {
    icon: 'reply',
    name: 'Response',
    target: { doc: 'reference/response/response' },
    text: 'A status, headers and a body; Response.text, Response.json and Response.notFound build common ones.',
  },
  {
    icon: 'braces',
    name: 'Endpoint',
    target: { category: 'Declarative Endpoints' },
    text: 'An API described as data: implement it as a route, call it with a typed client, or generate OpenAPI.',
  },
  {
    icon: 'layers',
    name: 'Middleware',
    target: { doc: 'reference/aop/middleware' },
    text: 'Adds behaviour around routes, such as CORS, timeouts, logging and authentication.',
  },
];

export const TASKS = [
  {
    title: 'Serve HTTP Requests',
    links: [
      { label: 'Server', doc: 'reference/server' },
      { label: 'Routes', doc: 'reference/routing/routes' },
      { label: 'Handler', doc: 'reference/handler' },
    ],
  },
  {
    title: 'Call Other Services',
    links: [
      { label: 'Client', doc: 'reference/client' },
      { label: 'ConnectionPoolConfig', doc: 'reference/configs/connection-pool' },
    ],
  },
  {
    title: 'Match Methods and Paths',
    links: [
      { label: 'RoutePattern', doc: 'reference/routing/route_pattern' },
      { label: 'PathCodec', doc: 'reference/routing/path_codec' },
    ],
  },
  {
    title: 'Read and Write Bodies',
    links: [
      { label: 'Body', category: 'Message Body' },
      { label: 'Form Data', doc: 'reference/body/form' },
      { label: 'BinaryCodecs', doc: 'reference/body/binary_codecs' },
    ],
  },
  {
    title: 'Work with Headers and Cookies',
    links: [
      { label: 'Headers', category: 'Headers' },
      { label: 'Cookies', doc: 'reference/headers/session/cookies' },
      { label: 'Flash', doc: 'reference/headers/session/flash' },
    ],
  },
  {
    title: 'Add Middleware',
    links: [
      { label: 'Middleware', doc: 'reference/aop/middleware' },
      { label: 'HandlerAspect', doc: 'reference/aop/handler_aspect' },
      { label: 'Request-scoped Context', category: 'Request-scoped Context' },
    ],
  },
  {
    title: 'Describe an API with Endpoints',
    links: [
      { label: 'Endpoint', category: 'Declarative Endpoints' },
      { label: 'HttpCodec', doc: 'reference/http-codec' },
    ],
  },
  {
    title: 'Test Routes and Clients',
    links: [
      { label: 'TestServer', doc: 'reference/zio-http-testkit/test-server' },
      { label: 'TestClient', doc: 'reference/zio-http-testkit/test-client' },
      { label: 'HttpTestAspect', doc: 'reference/zio-http-testkit/http-test-aspect' },
    ],
  },
];

export const LANDING_DOC_ID = 'reference/index';

const isCategory = (item) => !!item && item.type === 'category';
const isLink = (item) => !!item && item.type === 'link';

// A category with `link: { type: 'generated-index' }` gets a page under /category/ that only lists its items. The
// landing page lists them itself, so it does not link to that page or count it.
export const isGeneratedIndex = (href) => !!href && href.startsWith('/category/');

// The category's own doc page, or null for none or a generated index.
const ownPage = (item) =>
  item.href && !isGeneratedIndex(item.href) ? item.href : null;

export function areaKey(item) {
  return isCategory(item) ? item.label : item.docId;
}

// The AREAS entry of a top-level sidebar item. Docusaurus turns a category without items into a link that keeps the
// category's label, so a link is also looked up by its label.
export function areaInfo(item) {
  return AREAS[areaKey(item)] || (isLink(item) && AREAS[item.label]) || null;
}

// Every page under a sidebar item, depth first, in sidebar order: its links, and the categories that have a doc page of
// their own. Each entry is { label, href }.
export function pagesOf(item) {
  if (isLink(item)) return [{ label: item.label, href: item.href }];
  if (!isCategory(item)) return [];
  const own = ownPage(item) ? [{ label: item.label, href: item.href }] : [];
  return own.concat(...item.items.map(pagesOf));
}

// The top-level areas of the reference sidebar, without the landing page itself. Each area has a name, an icon, a
// one-line text (null when AREAS has no entry), its own doc page (null for a generated index), a page count, and its
// pages in groups: one group without a title for the pages directly under it, then one group per sub-category.
export function buildAreas(sidebarItems) {
  return sidebarItems
    .filter(
      (item) =>
        (isLink(item) || isCategory(item)) && item.docId !== LANDING_DOC_ID,
    )
    .map((item) => {
      const info = areaInfo(item) || {};
      const groups = [];
      if (isCategory(item)) {
        const loose = item.items
          .filter(isLink)
          .map((link) => ({ label: link.label, href: link.href }));
        if (loose.length > 0)
          groups.push({ title: null, href: null, pages: loose });
        for (const sub of item.items.filter(isCategory)) {
          groups.push({
            title: sub.label,
            href: ownPage(sub),
            pages: sub.items.flatMap(pagesOf),
          });
        }
      }
      return {
        key: areaKey(item),
        name: info.name || item.label,
        icon: info.icon || 'book',
        text: info.text || null,
        href: isCategory(item) ? ownPage(item) : item.href,
        count: pagesOf(item).length,
        groups,
      };
    });
}

// The href of a { doc } or { category } target in the sidebar, or null when the sidebar has no such page.
export function resolve(sidebarItems, target) {
  for (const item of sidebarItems) {
    if (target.doc && isLink(item) && item.docId === target.doc)
      return item.href;
    if (isCategory(item)) {
      if (target.category && item.label === target.category && item.href)
        return item.href;
      const found = resolve(item.items, target);
      if (found) return found;
    }
  }
  return null;
}
