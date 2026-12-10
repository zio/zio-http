/**
 * The numbered index-list rows used on category index pages and on the
 * DocCardList pages (/reference/, /examples/). Styles: `.zh-index*` in
 * src/css/custom.css.
 */
import React from 'react';
import {
  extractLeadingEmoji,
  useDocCardDescriptionCategoryItemsPlural,
} from '@docusaurus/theme-common/internal';
import {
  useDocById,
  findFirstSidebarItemLink,
  filterDocCardListItems,
} from '@docusaurus/plugin-content-docs/client';
import Link from '@docusaurus/Link';

function IndexRow({number, href, label, description}) {
  // Sidebar labels may start with an emoji (the old card icon): drop it.
  const {rest} = extractLeadingEmoji(label);
  return (
    <li className="zh-index__item">
      <Link className="zh-index__row" to={href}>
        <span className="zh-index__num" aria-hidden="true">
          {String(number).padStart(2, '0')}
        </span>
        <span className="zh-index__body">
          <span className="zh-index__name">{rest.trim()}</span>
          {description && <span className="zh-index__desc">{description}</span>}
        </span>
        <span className="zh-index__arrow" aria-hidden="true">
          →
        </span>
      </Link>
    </li>
  );
}

function CategoryIndexItem({item, number}) {
  const href = findFirstSidebarItemLink(item);
  const categoryItemsPlural = useDocCardDescriptionCategoryItemsPlural();
  if (!href) {
    return null;
  }
  return (
    <IndexRow
      number={number}
      href={href}
      label={item.label}
      description={item.description ?? categoryItemsPlural(item.items.length)}
    />
  );
}

function LinkIndexItem({item, number}) {
  const doc = useDocById(item.docId ?? undefined);
  return (
    <IndexRow
      number={number}
      href={item.href}
      label={item.label}
      description={item.description ?? doc?.description}
    />
  );
}

function IndexItem({item, number}) {
  if (item.type === 'category') {
    return <CategoryIndexItem item={item} number={number} />;
  }
  return <LinkIndexItem item={item} number={number} />;
}

/** The `<ol>` of rows for a list of sidebar items (already filtered or not). */
export default function DocIndexList({items, className}) {
  const filtered = filterDocCardListItems(items);
  return (
    <ol className={['zh-index__list', className].filter(Boolean).join(' ')}>
      {filtered.map((item, index) => (
        <IndexItem key={index} item={item} number={index + 1} />
      ))}
    </ol>
  );
}
