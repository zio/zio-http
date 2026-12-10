/**
 * Ejected from @docusaurus/theme-classic (DocCategoryGeneratedIndexPage) and
 * changed to the Concepts index-list design: title and lead on the left, the
 * category's pages as numbered rows on the right, each with its full
 * description (no truncation) and no emoji icon. Used by every sidebar
 * category with `type: "generated-index"`. Styles: `.zh-index*` in
 * src/css/custom.css; the sidebar is hidden by `html.zh-category-index`.
 */
import React from 'react';
import {HtmlClassNameProvider, PageMetadata} from '@docusaurus/theme-common';
import {useCurrentSidebarCategory} from '@docusaurus/plugin-content-docs/client';
import useBaseUrl from '@docusaurus/useBaseUrl';
import DocIndexList from '@site/src/components/DocIndexList';
import DocPaginator from '@theme/DocPaginator';
import DocVersionBanner from '@theme/DocVersionBanner';
import DocVersionBadge from '@theme/DocVersionBadge';
import DocBreadcrumbs from '@theme/DocBreadcrumbs';
import Heading from '@theme/Heading';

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
        <DocIndexList items={category.items} />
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
  // Marks <html> so the stylesheet can leave the sidebar out on this page: the
  // index lists the category itself. Docusaurus also sets this class in the
  // static HTML, so the sidebar never flashes.
  return (
    <HtmlClassNameProvider className="zh-category-index">
      <DocCategoryGeneratedIndexPageMetadata {...props} />
      <DocCategoryGeneratedIndexPageContent {...props} />
    </HtmlClassNameProvider>
  );
}
