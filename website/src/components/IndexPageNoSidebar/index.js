/**
 * Put this in an MDX page that is an index of its section. It marks <html>
 * with `zh-index-page`, and the stylesheet then leaves the sidebar out
 * (see `html.zh-index-page` in src/css/custom.css). Docusaurus sets the class
 * in the static HTML too, so the sidebar never flashes.
 */
import React from 'react';
import {HtmlClassNameProvider} from '@docusaurus/theme-common';

export default function IndexPageNoSidebar() {
  return (
    <HtmlClassNameProvider className="zh-index-page">
      <></>
    </HtmlClassNameProvider>
  );
}
