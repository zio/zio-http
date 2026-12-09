/**
 * Ejected from @docusaurus/theme-classic (DocCategoryGeneratedIndexPage) and
 * changed to the Concepts index-list design: title and lead on the left, the
 * category's pages as numbered rows on the right, each with its full
 * description (no truncation) and no emoji icon. Used by every sidebar
 * category with `type: "generated-index"`. Styles: `.zh-index*` in
 * src/css/custom.css.
 */
import React from 'react';
import {PageMetadata} from '@docusaurus/theme-common';
import {
  extractLeadingEmoji,
  useDocCardDescriptionCategoryItemsPlural,
} from '@docusaurus/theme-common/internal';
import {
  useCurrentSidebarCategory,
  useDocById,
  filterDocCardListItems,
  findFirstSidebarItemLink,
} from '@docusaurus/plugin-content-docs/client';
import useBaseUrl from '@docusaurus/useBaseUrl';
import Link from '@docusaurus/Link';
import DocPaginator from '@theme/DocPaginator';
import DocVersionBanner from '@theme/DocVersionBanner';
import DocVersionBadge from '@theme/DocVersionBadge';
import DocBreadcrumbs from '@theme/DocBreadcrumbs';
import Heading from '@theme/Heading';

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

function DocCategoryGeneratedIndexPageMetadata({categoryGeneratedIndex}) {
  return (
    <PageMetadata
      title={categoryGeneratedIndex.title}
      description={categoryGeneratedIndex.description}
      keywords={categoryGeneratedIndex.keywords}
      image={useBaseUrl(categoryGeneratedIndex.image)}
    />
  );
}

function DocCategoryGeneratedIndexPageContent({categoryGeneratedIndex}) {
  const category = useCurrentSidebarCategory();
  const items = filterDocCardListItems(category.items);
  return (
    <div className="zh-index">
      <DocVersionBanner />
      <DocBreadcrumbs />
      <DocVersionBadge />
      <div className="zh-index__layout">
        <header className="zh-index__head">
          <Heading as="h1" className="zh-index__title">
            {categoryGeneratedIndex.title}
          </Heading>
          {categoryGeneratedIndex.description && (
            <p className="zh-index__lead">{categoryGeneratedIndex.description}</p>
          )}
        </header>
        <ol className="zh-index__list">
          {items.map((item, index) => (
            <IndexItem key={index} item={item} number={index + 1} />
          ))}
        </ol>
      </div>
      <footer className="margin-top--md">
        <DocPaginator
          previous={categoryGeneratedIndex.navigation.previous}
          next={categoryGeneratedIndex.navigation.next}
        />
      </footer>
    </div>
  );
}

export default function DocCategoryGeneratedIndexPage(props) {
  return (
    <>
      <DocCategoryGeneratedIndexPageMetadata {...props} />
      <DocCategoryGeneratedIndexPageContent {...props} />
    </>
  );
}
