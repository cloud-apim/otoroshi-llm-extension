// The markdown shown by the pages of the backoffice (src/main/resources/cloudapim/extensions/ai/Markdown.js), with the
// version of showdown Otoroshi gives to its extensions, run with `npm test` (node --test).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { JSDOM } from 'jsdom';
import showdown from 'showdown';

const PAGES = new URL('../../../src/main/resources/cloudapim/extensions/ai/', import.meta.url);
const { window } = new JSDOM('', { url: 'https://otoroshi.oto.tools/bo/dashboard/' });

// the pages are pieces of one script, that gives them React and showdown
const Markdown = new Function('React', 'showdown', 'window', 'DOMParser', `${readFileSync(new URL('Markdown.js', PAGES), 'utf8')}\nreturn Markdown;`)(React, showdown, window, window.DOMParser);

// what is in the div of the component (react puts the preloads of the images before it, when it renders on a server)
const render = (text) => renderToStaticMarkup(React.createElement(Markdown, { text })).match(/^(?:<link[^>]*>)*<div>(.*)<\/div>$/s)[1];
const parsed = (text) => new JSDOM(render(text)).window.document;
const link = (href, content, title) => `<a href="${href}"${title ? ` title="${title}"` : ''} target="_blank" rel="noopener noreferrer">${content}</a>`;

test('a text is formatted', () => {
  assert.equal(render('hello **bold** *it* `code` and 1 < 2 & 3'), '<p>hello <strong>bold</strong> <em>it</em> <code>code</code> and 1 &lt; 2 &amp; 3</p>');
  assert.equal(render('# Title\n\ntext\n\n---\n\n> quoted'), '<h1>Title</h1>\n<p>text</p>\n<hr/>\n<blockquote>\n  <p>quoted</p>\n</blockquote>');
  assert.equal(render('- one\n- two'), '<ul>\n<li>one</li>\n<li>two</li>\n</ul>');
  assert.equal(render('3. three\n4. four'), '<ol start="3">\n<li>three</li>\n<li>four</li>\n</ol>');
  assert.equal(render(''), '');
});

test('a code block keeps its text as it is, and its language', () => {
  assert.equal(render('```html\n<script>alert(1)</script>\n<b>x</b>\n```'), '<pre><code class="language-html">&lt;script&gt;alert(1)&lt;/script&gt;\n&lt;b&gt;x&lt;/b&gt;</code></pre>');
  assert.equal(render('`<img src=x onerror=alert(1)>`'), '<p><code>&lt;img src=x onerror=alert(1)&gt;</code></p>');
});

test('a table keeps the alignment of its columns', () => {
  const table = parsed('| a | b |\n|:--|--:|\n| 1 | **2** |').querySelector('table');
  assert.deepEqual([...table.querySelectorAll('thead th')].map((c) => [c.textContent, c.style.textAlign]), [['a', 'left'], ['b', 'right']]);
  assert.deepEqual([...table.querySelectorAll('tbody td')].map((c) => [c.innerHTML, c.style.textAlign]), [['1', 'left'], ['<strong>2</strong>', 'right']]);
});

test('a task list shows its boxes', () => {
  const boxes = [...parsed('- [x] done\n- [ ] todo').querySelectorAll('li input')];
  assert.deepEqual(boxes.map((b) => [b.type, b.disabled, b.hasAttribute('checked')]), [['checkbox', true, true], ['checkbox', true, false]]);
});

test('links open apart', () => {
  assert.equal(render('[docs](https://example.com/a?b=1&c=2 "The docs")'), `<p>${link('https://example.com/a?b=1&amp;c=2', 'docs', 'The docs')}</p>`);
  assert.equal(render('see https://example.com/x'), `<p>see ${link('https://example.com/x', 'https://example.com/x')}</p>`);
  assert.equal(render('[mail](mailto:a@example.com)'), `<p>${link('mailto:a@example.com', 'mail')}</p>`);
  assert.equal(render('[routes](/bo/dashboard/routes)'), `<p>${link('https://otoroshi.oto.tools/bo/dashboard/routes', 'routes')}</p>`);
});

test('a link of another protocol is its text', () => {
  [
    '[x](javascript:alert(1))',
    '[x](JaVaScRiPt:alert(1))',
    '[x](data:text/html,<script>alert(1)</script>)',
    '[x](vbscript:msgbox(1))',
    '[x](blob:https://otoroshi.oto.tools/1)',
    '<a href="javascript:alert(1)">x</a>',
    '<a href=" \n java\tscript:alert(1)">x</a>',
    '<a href="&#106;avascript&#58;alert(1)">x</a>',
    '<a href="\u0001javascript:alert(1)">x</a>',
    '<a xlink:href="javascript:alert(1)">x</a>',
  ].forEach((text) => {
    const doc = parsed(text);
    assert.deepEqual([...doc.querySelectorAll('[href]')].map((a) => new URL(a.href).protocol).filter((p) => p !== 'https:'), [], text);
    assert.ok(!/javascript:|vbscript:|data:|blob:/i.test(doc.body.innerHTML.replace(/>[^<]*</g, '><')), text);
    assert.ok(doc.body.textContent.includes('x'), text);
  });
});

test('images of other sites are shown, the ones of the backoffice are their text', () => {
  assert.equal(render('![a cat](https://example.com/cat.png =100x50 "Cat")'), '<p><img src="https://example.com/cat.png" alt="a cat" title="Cat" width="100" height="50" referrerPolicy="no-referrer"/></p>');
  assert.equal(render('![a cat](/bo/api/something)'), '<p>a cat</p>');
  assert.equal(render('![a cat](https://otoroshi.oto.tools/bo/api/something)'), '<p>a cat</p>');
  assert.equal(render('<img src="data:image/svg+xml,<svg onload=alert(1)>" alt="a cat">').includes('<img'), false);
});

test('the html of a text gives its text and its formatting, nothing else', () => {
  const allowed = readFileSync(new URL('Markdown.js', PAGES), 'utf8').match(/MarkdownElements = \[([^\]]+)\]/)[1].match(/[a-z]+\d?/g);
  const attributes = ['href', 'title', 'target', 'rel', 'src', 'alt', 'width', 'height', 'referrerpolicy', 'type', 'checked', 'disabled', 'readonly', 'class', 'start', 'style'];
  [
    '<script>alert(1)</script>',
    '<img src=x onerror=alert(1)>',
    '<img src="https://example.com/x.png" onload="alert(1)" style="position:fixed;inset:0">',
    '<p onclick="alert(1)" onmouseover=alert(1) id="root" class="modal" style="position:fixed;inset:0">x</p>',
    '<svg onload=alert(1)><script>alert(1)</script><a href="https://example.com">x</a></svg>',
    '<svg><animate onbegin=alert(1) attributeName=x dur=1s></svg>',
    '<math><mtext><table><mglyph><style><!--</style><img title="--&gt;&lt;img src=1 onerror=alert(1)&gt;">',
    '<iframe src="javascript:alert(1)"></iframe>',
    '<iframe srcdoc="<script>alert(1)</script>"></iframe>',
    '<object data="data:text/html,<script>alert(1)</script>"></object><embed src="x">',
    '<form action="/bo/api/x" method="post"><input name="a" value="b"><input type="image" src="x"><button formaction="javascript:alert(1)">go</button></form>',
    '<style>body { display: none }</style>',
    '<link rel="stylesheet" href="https://example.com/x.css"><meta http-equiv="refresh" content="0;url=https://example.com"><base href="https://example.com/">',
    '<details open ontoggle=alert(1)>x</details>',
    '<video><source onerror=alert(1)></video><audio src=x onerror=alert(1)>',
    '<noscript><p title="</noscript><img src=x onerror=alert(1)>">',
    '<template><img src=x onerror=alert(1)></template>',
    '<custom-element is="x">x</custom-element>',
    '| <img src=x onerror=alert(1)> |\n|---|\n| <b onclick=alert(1)>x</b> |',
    '# <img src=x onerror=alert(1)>',
    '```js" onmouseover="alert(1)\ncode\n```',
    '![x" onerror="alert(1)](https://example.com/x.png)',
    '[x](https://example.com/"onmouseover="alert(1))',
  ].forEach((text) => {
    [...parsed(text).body.querySelectorAll('*')].forEach((element) => {
      assert.ok(allowed.includes(element.localName), `${element.outerHTML} of ${text}`);
      [...element.attributes].forEach((a) => assert.ok(attributes.includes(a.name), `${a.name} of ${text}`));
      assert.ok(!element.style.position, text);
    });
  });
  assert.equal(render('before <b onclick="alert(1)">bold</b> <span style="color:red">red</span> after'), '<p>before <b>bold</b> red after</p>');
  assert.equal(render('<script>alert(1)</script>'), '');
});

test('no page puts html in the page by itself', () => {
  readdirSync(PAGES).filter((name) => name.endsWith('.js')).forEach((name) => {
    assert.ok(!readFileSync(new URL(name, PAGES), 'utf8').includes('dangerouslySetInnerHTML'), name);
  });
});
