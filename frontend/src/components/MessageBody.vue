<script setup lang="ts">
import { errorText } from '../jolt';
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue';
import { accentByKey } from '../accents';
import { api } from '../api';
import { scheme, theme } from '../theme';
import { showToast } from '../ui';

// Email HTML is untrusted. It is shown in a frame with no scripts, and a CSP that blocks everything except inline styles
// (and images from the network only when the user has allowed them). allow-same-origin is there only so the page can
// measure the frame's height; without scripts nothing inside can use it.

const props = defineProps<{ html: string; loadImages: boolean }>();

const frame = ref<HTMLIFrameElement | null>(null);
const height = ref(120);

// Values of a colour or background that change nothing.
const NO_COLOUR = new Set(['', 'none', 'transparent', 'inherit', 'initial', 'unset', 'revert', 'currentcolor', 'rgba(0, 0, 0, 0)']);

/** Whether the message sets a text colour or a background anywhere. */
function bringsColours(html: string): boolean {
  const parsed = new DOMParser().parseFromString(html, 'text/html'); // an inert document: nothing in it loads or runs
  if (parsed.querySelector('[bgcolor], font[color]')) return true;
  return [...parsed.querySelectorAll<HTMLElement>('[style]')].some(({ style }) =>
    [style.color, style.backgroundColor, style.backgroundImage].some((value) => !NO_COLOUR.has(value.toLowerCase())),
  );
}

// Mail with colours of its own is written for a white page with dark text, and often sets only one of the two (a white box,
// say). With a dark theme's light text that is unreadable, so in dark mode such a message gets a light page. Mail without
// colours, plain text included, follows the theme.
const coloured = computed(() => bringsColours(props.html));
const paper = computed(() => scheme.value === 'dark' && coloured.value);

const srcdoc = computed(() => {
  // Read the colours from the page so the message matches the current theme. `scheme` makes this recompute on a theme change.
  const light = paper.value || scheme.value === 'light';
  const css = getComputedStyle(document.documentElement);
  const colour = (themed: string, onPaper: string): string => css.getPropertyValue(paper.value ? onPaper : themed).trim();
  const text = colour('--text', '--paper-text');
  const muted = colour('--text-2', '--paper-text-2');
  const border = colour('--border-strong', '--paper-border');
  const bg = colour('--bg', '--paper');
  const accent = paper.value ? accentByKey(theme.accent).light : css.getPropertyValue('--accent').trim();
  const page = paper.value ? `padding: 16px 18px; background: ${bg};` : 'background: transparent;';
  const imageSources = props.loadImages ? 'https: data:' : 'data:';
  return `<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src ${imageSources}">
<style>
  html { color-scheme: ${light ? 'light' : 'dark'}; }
  body { margin: 0; ${page} font: 14.5px/1.6 system-ui, 'Segoe UI', 'Noto Sans', sans-serif; color: ${text}; overflow-wrap: anywhere; }
  ::selection { background: color-mix(in srgb, ${accent} 18%, ${bg}); }
  p { margin: 0 0 14px; }
  a { color: ${accent}; }
  blockquote { margin: 0 0 14px; padding-left: 12px; border-left: 2px solid ${border}; color: ${muted}; }
  img { max-width: 100%; height: auto; }
</style></head><body>${props.html}</body></html>`;
});

function fit(): void {
  const doc = frame.value?.contentDocument;
  // The height of the content itself: scrollHeight would never go below the frame's own height, so the frame could not shrink again.
  if (doc) height.value = Math.max(40, Math.ceil(doc.documentElement.getBoundingClientRect().height));
}

// The text reflows when the pane gets wider or narrower (the splitter, the window) and when images arrive, so the height
// is measured again whenever the message inside changes size, not only when it loads.
let watcher: ResizeObserver | undefined;
function watchSize(): void {
  watcher?.disconnect();
  const doc = frame.value?.contentDocument;
  if (!doc) return;
  doc.addEventListener('click', openLink);
  doc.addEventListener('auxclick', openLink);
  watcher =new ResizeObserver(fit);
  watcher.observe(doc.documentElement);
  fit();
}
onBeforeUnmount(() => watcher?.disconnect());

// A link in a message never navigates the frame or the app: it goes to the system browser. The frame has no scripts, so
// this listener (ours, added from the page) is the only code that sees the click. Middle-click is handled the same way.
function openLink(event: Event): void {
  const link = (event.target as Element | null)?.closest?.('a[href]');
  if (!link) return;
  event.preventDefault();
  if (event.type === 'auxclick' && (event as MouseEvent).button !== 1) return;
  api.openExternal((link as HTMLAnchorElement).href).catch((e) => {
    showToast('Could not open the link', errorText(e), true);
  });
}

watch(srcdoc, () => nextTick(fit));
</script>

<template>
  <iframe ref="frame" class="body" :class="{ paper }" sandbox="allow-same-origin" :srcdoc="srcdoc" :style="{ height: height + 'px' }" title="Message" @load="watchSize"></iframe>
</template>

<style scoped>
.body {
  display: block;
  width: 100%;
  border: 0;
  background: transparent;
}
.body.paper {
  border-radius: var(--radius-lg);
}
</style>
