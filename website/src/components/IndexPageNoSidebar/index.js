/**
 * Put this in an MDX page that is an index of its section. It marks <html>
 * with `zh-index-page`, and the stylesheet then leaves the sidebar out
 * (see `html.zh-index-page` in src/css/custom.css). Docusaurus sets the class
 * in the static HTML too, so the sidebar never flashes.
 *
 * A component that needs a class of its own on <html> (the Reference landing
 * page widens the column with it) passes `className` and renders its content
 * as children: two sibling providers would not combine their classes.
 */
import React from 'react';
import clsx from 'clsx';
import {HtmlClassNameProvider} from '@docusaurus/theme-common';

export default function IndexPageNoSidebar({className, children}) {
  return (
    <HtmlClassNameProvider className={clsx('zh-index-page', className)}>
      <>{children}</>
    </HtmlClassNameProvider>
  );
}
