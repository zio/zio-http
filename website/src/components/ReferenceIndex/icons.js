/**
 * The icons of the Reference landing page, from the Lucide set the homepage
 * uses (react-icons/lu). model.mjs names them; ICON_NAMES there must match the
 * keys here. An unknown name falls back to `book`.
 */
import React from 'react';
import {
  LuBookOpen,
  LuBraces,
  LuCodeXml,
  LuCompass,
  LuFlaskConical,
  LuInbox,
  LuLayers,
  LuMail,
  LuPackage,
  LuArrowLeftRight,
  LuReply,
  LuRoute,
  LuSend,
  LuServer,
  LuSlidersHorizontal,
  LuSparkles,
  LuSquareFunction,
} from 'react-icons/lu';

const ICONS = {
  book: LuBookOpen,
  compass: LuCompass,
  server: LuServer,
  send: LuSend,
  route: LuRoute,
  function: LuSquareFunction,
  inbox: LuInbox,
  reply: LuReply,
  mail: LuMail,
  code: LuCodeXml,
  braces: LuBraces,
  layers: LuLayers,
  package: LuPackage,
  socket: LuArrowLeftRight,
  flask: LuFlaskConical,
  sliders: LuSlidersHorizontal,
  sparkles: LuSparkles,
};

export default function Icon({name, size = 20}) {
  const Svg = ICONS[name] || ICONS.book;
  return <Svg size={size} aria-hidden="true" focusable="false" />;
}
