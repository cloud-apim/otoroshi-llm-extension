// Shows a text written in markdown, by a model or by the user. Every page that shows some uses this component: the html
// showdown makes of the text is parsed apart, in a document that loads and runs nothing, and only the elements and the
// attributes listed here are made again, by React. What a model writes stays a text, whatever html it holds.

const MarkdownElements = [
  'p', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'ul', 'ol', 'li', 'pre', 'code', 'blockquote', 'hr', 'br', 'strong', 'b', 'em', 'i',
  'del', 's', 'sup', 'sub', 'table', 'thead', 'tbody', 'tr', 'th', 'td', 'a', 'img', 'input',
];

const MarkdownConverter = showdown ? new showdown.Converter({
  omitExtraWLInCodeBlocks: true,
  ghCompatibleHeaderId: true,
  parseImgDimensions: true,
  simplifiedAutoLink: true,
  tables: true,
  tasklists: true,
  requireSpaceBeforeHeadingText: true,
  ghMentions: true,
  emoji: true,
  ghMentionsLink: '/{u}',
  flavor: 'github',
}) : null;

// the address as the browser reads it, when its protocol is one of the given ones
function markdownUrl(value, protocols) {
  try {
    const url = new URL(value || '', window.location.href);
    return protocols.includes(url.protocol) ? url : null;
  } catch (e) {
    return null;
  }
}

function markdownElement(node, name, key) {
  const attr = (attrName, pattern) => {
    const value = node.getAttribute(attrName);
    return value !== null && (!pattern || pattern.test(value)) ? value : undefined;
  };
  const children = markdownNodes(node);
  switch (name) {
    case 'a': {
      const url = markdownUrl(attr('href'), ['http:', 'https:', 'mailto:']);
      if (!url) return React.createElement(React.Fragment, { key }, ...children);
      return React.createElement('a', { key, href: url.href, title: attr('title'), target: '_blank', rel: 'noopener noreferrer' }, ...children);
    }
    case 'img': {
      // an image is asked for as soon as it is shown: one of the backoffice would be a call made for the user
      const url = markdownUrl(attr('src'), ['http:', 'https:']);
      if (!url || url.origin === window.location.origin) return attr('alt') || null;
      const size = /^\d+%?$/;
      return React.createElement('img', { key, src: url.href, alt: attr('alt'), title: attr('title'), width: attr('width', size), height: attr('height', size), referrerPolicy: 'no-referrer' });
    }
    case 'input':
      // the box of a task list
      return attr('type') === 'checkbox' ? React.createElement('input', { key, type: 'checkbox', checked: node.hasAttribute('checked'), disabled: true, readOnly: true, style: { marginRight: 5 } }) : null;
    case 'code': {
      const language = (attr('class') || '').split(' ').find(c => /^language-[\w-]+$/.test(c));
      return React.createElement('code', { key, className: language }, ...children);
    }
    case 'ol':
      return React.createElement('ol', { key, start: attr('start', /^\d{1,9}$/) }, ...children);
    case 'li':
      return React.createElement('li', { key, style: node.classList.contains('task-list-item') ? { listStyleType: 'none' } : undefined }, ...children);
    case 'th':
    case 'td': {
      const textAlign = ['left', 'center', 'right'].find(align => align === node.style.textAlign);
      return React.createElement(name, { key, style: textAlign ? { textAlign } : undefined }, ...children);
    }
    default:
      return React.createElement(name, { key }, ...children);
  }
}

function markdownNodes(parent) {
  return Array.from(parent.childNodes).map((node, key) => {
    if (node.nodeType === 3) return node.nodeValue;
    if (node.nodeType !== 1) return null;
    // svg and math are not html, and what is in a script or a style is not a text
    if (node.namespaceURI !== 'http://www.w3.org/1999/xhtml') return null;
    const name = node.localName;
    if (name === 'script' || name === 'style') return null;
    if (MarkdownElements.includes(name)) return markdownElement(node, name, key);
    return React.createElement(React.Fragment, { key }, ...markdownNodes(node));
  });
}

function Markdown(props) {
  const nodes = React.useMemo(() => {
    if (!MarkdownConverter) return [props.text];
    return markdownNodes(new DOMParser().parseFromString(MarkdownConverter.makeHtml(props.text || ''), 'text/html').body);
  }, [props.text]);
  return React.createElement('div', { className: props.className, style: props.style }, ...nodes);
}
