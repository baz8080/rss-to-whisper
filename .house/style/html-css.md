# HTML, templates and CSS

Adds to `general.md`. Everything there applies. It covers hand-written HTML, templates (Nunjucks,
Thymeleaf, Python string templates) and CSS.

## HTML and templates

- Every value put into HTML is escaped by the repo's one escaping helper (`html.escape` in Python,
  the repo's `esc` in JS) or by the template engine's auto-escaping. Turning auto-escaping off for
  a value needs a comment giving the reason.
- Semantic elements first: `button` for actions, `a` for navigation, headings in order, a `label`
  for every input, `alt` text on every image that carries meaning (`alt=""` for decoration).
- Once a page's script is longer than a screen, move it to its own source file, so the formatter
  and the tests can reach it. The build can still put it back into the page, as uisce
  does with `zonefind.js`. If the page already has a long script, move it in its own PR.
- A change to a page is looked at rendered, at phone and desktop widths, before the PR says it
  works. If it was not looked at, say so in the PR's Where to look.

## Accessibility

Pages meet WCAG 2.2 AA, admin pages included.

- Text passes AA contrast against what it sits on (4.5:1, or 3:1 for large text and for icons and
  borders that carry meaning), in light and dark. Where colours come from tokens, a test checks
  each pair that is used (statusui's `test_text_tokens_pass_aa_contrast`).
- Colour is never the only signal: a coloured bar, chip or day cell also has a letter, a label or
  a caption.
- Everything works from the keyboard, and focus always shows. Never remove the focus ring; a rule
  that clips (`overflow`, `contain: paint`, `content-visibility`) leaves it room.
- Tap targets are at least 24 by 24 CSS pixels, and text inputs use at least a 16px font on phones,
  where a smaller one makes the browser zoom.
- `<html>` carries `lang`, and nothing moves on its own when the reader has asked for reduced motion
  (`prefers-reduced-motion`).
- A site with a Node toolchain runs axe (`@axe-core/playwright`, WCAG 2.2 AA tags) over every page
  in its sitemap at phone and desktop widths, as part of its tests (`check-a11y` in local-gifts and
  guitar-hub). A site without one holds its contrast in a test and is looked at by hand.

## CSS

1. **Shared looks are one rule.** A look several things share (a bordered card, a plain list, a
   sticky bar) is one rule listing every selector that has it, under a comment naming the look.
   Add a selector to that list rather than writing the look again.
2. **Sizes and colours come from named values** where the repo has them (a spacing scale, custom
   properties, or a shared package's tokens), not new raw `rem` or hex values. The repo's
   `docs/code-style.md` names them. A repo without a scale reuses the sizes it already uses rather
   than inventing new ones.
3. **Class names are words** (`.price-note`, not `.pn`). Compression makes a long name cost next to
   nothing, so nothing minifies them.
4. **Shared UI changes upstream.** Where a repo takes its tokens and components from a shared
   package (for example `statusui`), change the look there, not in the repo's own CSS.

## The cascade trap

Moving a declaration into an earlier shared rule can make it lose to a later rule of equal
specificity that it used to beat. Whenever a declaration moves up the file, look for later rules
with the same specificity touching the same property on the same elements. A computed-style diff
across pages, at phone and desktop widths, light and dark, catches this; reading the diff does not.
