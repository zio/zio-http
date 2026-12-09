/**
 * Ejected from @docusaurus/theme-classic (DocCardList) and changed to the
 * index-list design, the same rows as the category index pages. It is used by
 * the MDX index pages that place <DocCardList /> (/reference/ and /examples/).
 * Styles: `.zh-index*` in src/css/custom.css.
 */
import React from 'react';
import {useCurrentSidebarSiblings} from '@docusaurus/plugin-content-docs/client';
import {useLocation} from '@docusaurus/router';
import DocIndexList from '@site/src/components/DocIndexList';

const withoutTrailingSlash = (path) => path.replace(/\/+$/, '') || '/';

function DocCardListForCurrentSidebarCategory({className}) {
  const siblings = useCurrentSidebarSiblings();
  const {pathname} = useLocation();
  // The index page is itself listed in its sidebar (as "Reference" or
  // "Examples"); leave it out of its own list.
  const items = siblings.filter(
    (item) =>
      !(
        item.type === 'link' &&
        withoutTrailingSlash(item.href) === withoutTrailingSlash(pathname)
      ),
  );
  return <DocIndexList items={items} className={className} />;
}

export default function DocCardList(props) {
  const {items, className} = props;
  if (!items) {
    return <DocCardListForCurrentSidebarCategory {...props} />;
  }
  return <DocIndexList items={items} className={className} />;
}
